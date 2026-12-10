import Foundation
import Observation
import SwiftUI
import MangaCore
import MangaPlatform
public enum AppSection: String, CaseIterable, Identifiable {
    case library, recommendations, discovery, updates
    public var id: Self { self }
    public var title: String { switch self { case .library: "书架"; case .recommendations: "推荐"; case .discovery: "发现"; case .updates: "更新" } }
    public var icon: String { switch self { case .library: "books.vertical"; case .recommendations: "square.stack.3d.up"; case .discovery: "magnifyingglass"; case .updates: "sparkles" } }
}
@MainActor @Observable public final class AppContainer {
    public let store: LibraryStore
    public let sources: SourceService
    public let search: SearchService
    public let associations: AssociationService
    public let images: ImagePipeline
    public let downloads: DownloadManager
    public let updates: UpdateService
    public let navigation: NavigationState
    public let web: WebKitRenderer
    public let notificationService: NotificationService
    public let updateScheduler: UpdateScheduler
    public var library: [Work] = []
    public var catalog: [SourceWork] = []
    public var sourceList: [Source] = []
    public var sourceNames: [SourceID: String] = [:]
    public var downloadList: [DownloadTask] = []
    public var showDownloads = false
    public var downloadWorkID: WorkID?
    public var recommendationSnapshots: [SourceID: SourceRecommendations] = [:]
    public var recommendationCachedSourceIDs = Set<SourceID>()
    public var recommendationLoading = Set<SourceID>()
    public var recommendationErrors: [SourceID: String] = [:]
    public var genrePreviews: [SourceID: [CatalogSection]] = [:]
    public var updateStatuses: [UpdateCheckStatus] = []
    public var updateList: [UpdateObservation] = []
    public var history: [ReadingProgress] = []
    public var historyTitles: [ChapterID: String] = [:]
    public var workSourceIDs: [WorkID: Set<SourceWorkID>] = [:]
    public var settings = UserSettings()
    public var path: [Route] = []
    public var section: AppSection = .library
    public var message: String?
    public var started = false
    public var browsingBySource: [SourceID: [SourceWork]] = [:]
    public var catalogLoading = Set<SourceID>()
    public var catalogErrors: [SourceID: [String: MangaError]] = [:]
    public var discoverySearchScope = SearchScope.all
    public var discoverySearchSources: [Source] { SearchScope.searchableSources(in: sourceList) }
    public var searchResults: [SourceWork] = []
    public var searchErrors: [SourceID: String] = [:]
    public var searching = false
    public var preparingChapters = Set<ChapterID>()
    public var downloadPreparations: [SourceWorkID: DownloadPreparationState] = [:]
    @ObservationIgnored var preparationTasks: [SourceWorkID: Task<Void, Never>] = [:]
    @ObservationIgnored let preparationLimiter = DownloadPreparationLimiter(limit: 4)
    public var preparingBatch: Bool { downloadPreparations.values.contains { $0.isPreparing } }
    public var preparationSourceWorkIDs: Set<SourceWorkID> { Set(downloadPreparations.values.filter(\.isPreparing).map(\.sourceWorkID)) }
    public var preparationFailure: String? { downloadPreparations.values.compactMap(\.failure).first }
    public var preparationWorkTitle: String? { downloadPreparations.values.compactMap(\.workTitle).first }
    public var preparationExisting: Int { downloadPreparations.values.reduce(0) { $0 + $1.existing } }
    public var preparationCancelled: Bool { downloadPreparations.values.contains { $0.cancelled } }
    public var preparationSkipped: Int { downloadPreparations.values.reduce(0) { $0 + $1.skipped } }
    public var preparationTotal: Int { downloadPreparations.values.reduce(0) { $0 + $1.total } }
    public var preparationFinished: Int { downloadPreparations.values.reduce(0) { $0 + $1.finished } }
    public var preparationErrors: [ChapterID: String] { downloadPreparations.values.reduce(into: [:]) { $0.merge($1.errors) { _, latest in latest } } }
    public var preparationChapterTitles: [ChapterID: String] { downloadPreparations.values.reduce(into: [:]) { $0.merge($1.chapterTitles) { _, latest in latest } } }
    public var openingResults = Set<SourceWorkID>()
    @ObservationIgnored private var searchTask: Task<Void, Never>?
    @ObservationIgnored private var queryID = UUID()
    public static func defaultRoot() throws -> URL {
        let base = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        let root = base.appendingPathComponent("ChasingManga", isDirectory: true); try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true); return root
    }
    public init(root: URL? = nil, client injectedClient: (any HTTPClient)? = nil, registry: ParserRegistry? = nil, transfer injectedTransfer: (any PageTransferring)? = nil, notifications injectedNotifications: (any NotificationDelivering)? = nil, finishBackgroundEvents: @escaping @Sendable () -> Void = {}) throws {
        let root = try root ?? Self.defaultRoot(); try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let store = try LibraryStore(databaseURL: root.appendingPathComponent("library.sqlite")); self.store = store
        let contexts = AccessContextStore(); let scheduler = RequestScheduler(); let client = injectedClient ?? URLSessionHTTPClient(scheduler: scheduler, contexts: contexts)
        web = WebKitRenderer(contexts: contexts)
        sources = SourceService(store: store, registry: registry ?? ParserRegistry(adapters: BuiltinSources.adapters()), client: client, verifier: ImageVerifier(), renderer: web)
        search = SearchService(store: store, sources: sources); associations = AssociationService(store: store)
        let files = try PageFileStore(root: root)
        let sources = self.sources
        images = ImagePipeline(client: client, files: files, refresh: { page, _ in
            guard let chapter = try await store.chapter(id: page.id.chapterID), let resource = try await sources.pages(chapter: chapter).first(where: { $0.id == page.id }) else { throw MangaError.expiredResource }; return resource
        })
        let transfer = try injectedTransfer ?? BackgroundTransfer(root: root, contexts: contexts, scheduler: scheduler, finishEvents: finishBackgroundEvents)
        downloads = try DownloadManager(store: store, transfer: transfer, verifier: ImageVerifier(), root: root, refresh: { try await sources.pages(chapter: $0, priority: .download) })
        notificationService = NotificationService(); updates = UpdateService(store: store, sources: sources, notifications: injectedNotifications ?? notificationService)
        updateScheduler = UpdateScheduler(updates: updates); navigation = NavigationState(store: store, downloads: downloads)
        updateScheduler.didCheck = { [weak self] in try? await self?.refresh() }
    }
    public func start(registerBuiltins: Bool = true) async {
        guard !started else { return }; started = true
        await perform {
            if registerBuiltins {
                // Include tombstones and custom IDs so an upgrade preserves
                // user-configured or deleted equivalents of new built-ins.
                let existing = try await store.records(kind: "source", as: Source.self)
                for source in BuiltinSources.candidates() {
                    let base = try canonicalSourceURL(source.baseURL)
                    guard !existing.contains(where: { $0.id == source.id || $0.baseURL == base }) else { continue }
                    try await store.save(source: source)
                }
            }
            try await downloads.restore(); try await refresh()
        }
        if registerBuiltins { await prepareCatalog() }
        updateScheduler.onAppActive()
    }
    public func prepareCatalog() async {
        let available = sourceList.filter { $0.enabled && ($0.binding != nil || BuiltinSources.candidateAdapter(for: $0) != nil) }
        for source in available where browsingBySource[source.id] == nil {
            browsingBySource[source.id] = (try? await store.record(kind: "catalog-cache", key: source.id.key, as: [SourceWork].self)) ?? []
        }
        await withTaskGroup(of: Void.self) { group in
            for source in available { group.addTask { await self.inspectSource(source.id) } }
        }
    }
    public func inspectSource(_ id: SourceID) async {
        guard !catalogLoading.contains(id) else { return }
        catalogLoading.insert(id); defer { catalogLoading.remove(id) }
        do {
            let inspection = try await sources.inspectCatalog(sourceID: id)
            if !inspection.works.isEmpty { browsingBySource[id] = inspection.works }
            catalogErrors[id] = inspection.errors
            sourceList = try await store.sources()
        } catch is CancellationError { } catch { catalogErrors[id] = ["browse": (error as? MangaError) ?? .networkUnavailable] }
    }
    public func refresh() async throws {
        sourceNames = Dictionary(uniqueKeysWithValues: try await store.records(kind: "source", as: Source.self).map { ($0.id, $0.name) })
        library = try await store.library(); catalog = try await store.allSourceWorks(); sourceList = try await store.sources()
        downloadList = try await downloads.tasks(); updateList = try await updates.observations(); history = try await store.history(); settings = try await store.settings()
        var titles: [ChapterID: String] = [:]; for progress in history { titles[progress.chapterID] = try await store.chapter(id: progress.chapterID)?.title }
        updateStatuses = try await updates.checkStatuses()
        historyTitles = titles
        var sourceIDs: [WorkID: Set<SourceWorkID>] = [:]; for work in library { sourceIDs[work.id] = Set(try await store.sourceWorks(for: work.id).map(\.id)) }; workSourceIDs = sourceIDs
    }
    public func perform(_ action: () async throws -> Void) async { do { try await action() } catch is CancellationError { } catch { message = error.localizedDescription } }
    public func open(_ work: Work) async { await perform { path.append(try await navigation.open(workID: work.id)) } }
    public var validatedWorks: [SourceWork] {
        catalog.filter { work in sourceList.contains { $0.id == work.id.sourceID && $0.enabled && $0.capabilities.contains(.readable) } }
    }
    public func openWorkURL(_ url: URL, sourceID: SourceID) async {
        await perform {
            guard let source = try await store.source(id: sourceID), SourceScope.contains(url, in: source.baseURL) else { throw MangaError.invalidURL }
            let item = try await sources.loadWork(url: url, sourceID: sourceID)
            try await storeSelection(item)
        }
    }
    public func previewFile(report: DetectionReport, candidate: DetectionCandidate, page: PageResource) async throws -> URL {
        let id = PageID(chapterID: page.id.chapterID, externalID: "preview:" + report.detectionID.uuidString + ":" + candidate.id + ":" + page.id.externalID)
        let preview = PageResource(id: id, ordinal: page.ordinal, request: page.request, expiresAt: page.expiresAt)
        return try await images.file(for: preview, sourceID: report.sourceID)
    }
    public func select(_ result: SourceWork) async {
        guard !openingResults.contains(result.id) else { return }
        openingResults.insert(result.id); defer { openingResults.remove(result.id) }
        await perform { try await storeSelection(sources.loadWork(url: result.url, sourceID: result.id.sourceID)) }
    }
    private func storeSelection(_ item: DetectedWork) async throws {
        try await store.save(sourceWork: item.work, chapters: item.chapters)
        let grouped = try await store.createWork(from: item.work.id, onShelf: false)
        try await store.setPreferredSource(item.work.id, for: grouped.id)
        path.append(.work(grouped.id)); try await refresh()
    }
    public func addToShelf(_ workID: WorkID, sourceWorkID: SourceWorkID) async { await perform { try await store.setPreferredSource(sourceWorkID, for: workID); try await store.setOnShelf(true, workID: workID); try await updates.setFollowed(true, sourceWorkID: sourceWorkID); _ = await updates.check(sourceWorkIDs: [sourceWorkID]); try await refresh() } }
    public func sourceName(_ id: SourceID) -> String { sourceList.first { $0.id == id }?.name ?? sourceNames[id] ?? "已删除的来源" }
    public func searchDiscovery(_ query: String) {
        searchFor(query, sourceIDs: discoverySearchScope.sourceIDs(in: sourceList))
    }
    public func searchFor(_ query: String, sourceIDs: [SourceID]) {
        searchTask?.cancel(); queryID = UUID(); let id = queryID; searchResults = []; searchErrors = [:]
        guard !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, !sourceIDs.isEmpty else { searching = false; Task { await search.cancel() }; return }
        searching = true
        searchTask = Task { @MainActor in
            do { try await Task.sleep(for: .milliseconds(300)) } catch { return }
            for await event in await search.search(query: query, sourceIDs: sourceIDs, queryID: id) {
                guard !Task.isCancelled, queryID == event.queryID else { continue }
                switch event { case .results(_, _, let works): searchResults += works; case .failure(_, let source, let error): searchErrors[source] = error.localizedDescription; case .finished: searching = false }
            }
            if queryID == id { searching = false }
        }
    }
    public func cancelSearch() { searchTask?.cancel(); searching = false; Task { await search.cancel() } }
    public func setEnabled(_ enabled: Bool, sourceID: SourceID) async { await perform { try await sources.setEnabled(enabled, sourceID: sourceID); if !enabled { try await downloads.pause(sourceID: sourceID) }; try await refresh() } }
    public func removeSource(_ id: SourceID) async { await perform { try await downloads.pause(sourceID: id); try await sources.remove(sourceID: id); await web.remove(sourceID: id); try await refresh() } }
    public func saveSettings() async { await perform { try await store.save(settings: settings) } }
}

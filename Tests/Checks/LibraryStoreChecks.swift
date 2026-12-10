import Foundation
import MangaCore
public let libraryStoreChecks: [Check] = [
    Check("LibraryStoreTests.retiredBuiltinsPreserveOfflineLibraryOnReopen") {
        let dir = try Samples.temporaryDirectory(); defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("library.sqlite")
        let old = try LibraryStore(databaseURL: url)
        let source = Source(id: SourceID(rawValue: UUID(uuidString: "00000000-0000-0000-0000-000000000111")!), name: "原来源名称", baseURL: URL(string: "https://www.77hh.net/")!, capabilities: .readable)
        try await old.save(source: source)
        let work = Samples.work(source); let chapter = Samples.chapter(work); let pages = Samples.pages(chapter)
        try await old.save(sourceWork: work, chapters: [chapter])
        let book = try await old.createWork(from: work.id)
        try await old.save(progress: ReadingProgress(chapterID: chapter.id, pageID: pages[1].id, fraction: 0.75))
        var download = DownloadTask(chapter: chapter, pages: pages, sourceSnapshot: source); download.state = .completed; download.completedPages = pages.count
        try await old.saveRecord(kind: "download", key: download.id.uuidString, value: download)
        let queued = DownloadTask(chapter: chapter, pages: pages, sourceSnapshot: source)
        try await old.saveRecord(kind: "download", key: queued.id.uuidString, value: queued)
        let offline = dir.appendingPathComponent("offline.image"); try Data([1, 2, 3]).write(to: offline)
        let reopened = try LibraryStore(databaseURL: url)
        let active = try await reopened.sources(); let archived = try await reopened.source(id: source.id)
        try expect(!active.contains { $0.id == source.id }, "Retired builtins disappear from active source management")
        try expect(archived?.removed == true && archived?.enabled == false && archived?.name == source.name, "Keep a disabled tombstone and source name")
        try expect(try await reopened.sourceWorks(for: book.id).map(\.id) == [work.id], "Preserve shelf associations")
        try expect(try await reopened.progress(for: work.id)?.fraction == 0.75, "Preserve reading progress")
        try expect(try await reopened.chapters(for: work.id).count == 1, "Preserve chapter directory")
        try expect(try await reopened.downloadTask(id: download.id)?.state == .completed && Data(contentsOf: offline) == Data([1, 2, 3]), "Preserve completed downloads and offline bytes")
        let paused = try await reopened.downloadTask(id: queued.id)
        try expect(paused?.state == .paused && paused?.error == .unsupported("来源已停用或删除") && paused?.pages.map(\.id) == pages.map(\.id), "Pause pending transfers while preserving their resolved pages")
        let again = try LibraryStore(databaseURL: url)
        try expect(try await again.downloadTask(id: queued.id)?.generation == paused?.generation, "Repeated migration does not mutate paused transfer generations")
        try expect(try await again.source(id: source.id)?.revision == archived?.revision, "Retirement is idempotent")
    },
    Check("LibraryStoreTests.retirementPreservesCustomURLsAndNewInstallIdentities") {
        let candidates = BuiltinSources.candidates()
        let activeSuffixes = candidates.map { String($0.id.rawValue.uuidString.suffix(3)) }
        try expect(activeSuffixes == ["101", "102", "103", "104", "105", "106", "107", "108", "109", "112"], "Retire only the four confirmed unavailable sources without renumbering")
        try expect(candidates.last?.id.rawValue.uuidString.hasSuffix("000000000112") == true, "Filtering preserves IDs after a removed source")
        let dir = try Samples.temporaryDirectory(); defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("library.sqlite"); let store = try LibraryStore(databaseURL: url)
        let edited = Source(id: SourceID(rawValue: UUID(uuidString: "00000000-0000-0000-0000-000000000111")!), name: "自定义", baseURL: URL(string: "https://custom.test/")!)
        let custom = Source(name: "用户来源", baseURL: URL(string: "https://www.77hh.net/")!)
        try await store.save(source: edited); try await store.save(source: custom)
        var unavailable: [Source] = []
        for (suffix, host) in [("100", "www.manhuazhan.com"), ("110", "www.fengchemh.com"), ("113", "www.gugu5.com")] {
            let source = Source(id: SourceID(rawValue: UUID(uuidString: "00000000-0000-0000-0000-000000000" + suffix)!), name: host, baseURL: URL(string: "https://" + host + "/")!)
            unavailable.append(source); try await store.save(source: source)
        }
        let reopened = try LibraryStore(databaseURL: url)
        try expect(try await reopened.sources().count == 2, "Only exact builtin ID and original URL pairs are retired")
        for original in unavailable {
            let archived = try await reopened.source(id: original.id)
            try expect(archived?.removed == true && archived?.enabled == false && archived?.name == original.name, "Every retired builtin retains inactive metadata")
        }
    },
    Check("LibraryStoreTests.reopenRetainsSourceScopedProgress") {
        let dir = try Samples.temporaryDirectory(); defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("library.sqlite")
        let store = try LibraryStore(databaseURL: url)
        for source in [Samples.sourceA, Samples.sourceB] {
            try await store.save(source: source)
            let work = Samples.work(source); let chapter = Samples.chapter(work)
            try await store.save(sourceWork: work, chapters: [chapter])
            try await store.save(progress: ReadingProgress(chapterID: chapter.id, pageID: Samples.pages(chapter)[0].id, fraction: source.id == Samples.sourceA.id ? 0.25 : 0.75))
        }
        let reopened = try LibraryStore(databaseURL: url)
        let a = try await reopened.progress(for: Samples.work().id)
        let b = try await reopened.progress(for: Samples.work(Samples.sourceB).id)
        try expect(a?.fraction == 0.25 && b?.fraction == 0.75, "Source scoped progress survives reopening")
    },
    Check("LibraryStoreTests.mergeAndSplitRetainRecords") {
        let dir = try Samples.temporaryDirectory(); defer { try? FileManager.default.removeItem(at: dir) }
        let store = try LibraryStore(databaseURL: dir.appendingPathComponent("library.sqlite"))
        let a = Samples.work(); let b = Samples.work(Samples.sourceB)
        let chapter = Samples.chapter(b)
        try await store.save(sourceWork: a, chapters: [Samples.chapter(a)])
        try await store.save(sourceWork: b, chapters: [chapter])
        let book = try await store.createWork(from: a.id)
        try await store.link(b.id, to: book.id)
        try await store.save(progress: ReadingProgress(chapterID: chapter.id, pageID: Samples.pages(chapter)[1].id))
        let linked = try await store.sourceWorks(for: book.id)
        try expect(linked.count == 2, "Explicit linking shows both sources")
        try await store.unlink(b.id, from: book.id)
        let remaining = try await store.sourceWorks(for: book.id)
        let progress = try await store.progress(for: b.id)
        let library = try await store.library()
        try expect(remaining.count == 1 && progress?.pageID.externalID == "2" && library.count == 2, "Splitting preserves progress and creates separate shelf entry")
    },
    Check("LibraryStoreTests.emptyResponseDoesNotEraseChapters") {
        let dir = try Samples.temporaryDirectory(); defer { try? FileManager.default.removeItem(at: dir) }
        let store = try LibraryStore(databaseURL: dir.appendingPathComponent("library.sqlite"))
        let work = Samples.work(); try await store.save(sourceWork: work, chapters: [Samples.chapter(work)])
        try await store.save(sourceWork: work, chapters: [])
        let chapters = try await store.chapters(for: work.id)
        try expect(chapters.count == 1, "Empty network result must not clear known chapters")
    },
    Check("LibraryStoreTests.migratesWithoutDataLoss") {
        let dir = try Samples.temporaryDirectory(); defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("library.sqlite")
        let first = try LibraryStore(databaseURL: url); try await first.save(source: Samples.sourceA)
        let second = try LibraryStore(databaseURL: url); let sources = try await second.sources()
        try expect(sources.count == 1 && sources[0].name == "Source A", "Schema reopening preserves data")
    },
    Check("LibraryStoreTests.staleRevisionDoesNotBind") {
        let dir = try Samples.temporaryDirectory(); defer { try? FileManager.default.removeItem(at: dir) }
        let store = try LibraryStore(databaseURL: dir.appendingPathComponent("library.sqlite"))
        var source = Samples.sourceA; try await store.save(source: source)
        source.baseURL = URL(string: "https://a.test/new/")!; try await store.save(source: source)
        let saved = try await store.save(binding: ParserBinding(parserID: "old"), sourceID: source.id, expectedRevision: 0)
        try expect(!saved, "Edited sources reject stale bindings")
    }
]

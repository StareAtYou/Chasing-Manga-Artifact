import Foundation
public enum BuiltinSources {
    public static func candidates() -> [Source] {
        zip(["漫画站", "瓜子漫画", "DM5", "MangaDex", "xkcd（英文原创）", "包子漫画（org）", "MangaBZ", "ComicFury（英文原创）", "Dinosaur Comics（英文原创）", "多看漫画", "风车漫画", "77漫画", "好看漫画", "古古漫画（暂不可用）"], ["https://www.manhuazhan.com/", "https://www.guazimanhua.com/", "https://www.dm5.com/", "https://mangadex.org/", "https://xkcd.com/", "https://baozimh.org/", "https://www.mangabz.com/", "https://comicfury.com/", "https://www.qwantz.com/", "https://www.duokanmh.com/", "https://www.fengchemh.com/", "https://www.77hh.net/", "https://www.haokantxt.com/", "https://www.gugu5.com/"]).enumerated().map { index, value in
            Source(id: SourceID(rawValue: UUID(uuidString: "00000000-0000-0000-0000-\(String(format: "%012d", 100 + index))")!), name: value.0, baseURL: URL(string: value.1)!, enabled: index != 13)
        }.filter { !isRetired($0) }
    }
    /// Match the original identity and URL together so edited/custom sources survive upgrades.
    public static func isRetired(_ source: Source) -> Bool {
        let urls = [
            "00000000-0000-0000-0000-000000000100": "https://www.manhuazhan.com/",
            "00000000-0000-0000-0000-000000000110": "https://www.fengchemh.com/",
            "00000000-0000-0000-0000-000000000111": "https://www.77hh.net/",
            "00000000-0000-0000-0000-000000000113": "https://www.gugu5.com/"
        ]
        guard let original = urls[source.id.rawValue.uuidString.lowercased()],
              let canonical = try? canonicalSourceURL(source.baseURL) else { return false }
        return canonical == URL(string: original)
    }
    public static func adapters() -> [any SourceAdapter] { [GuaziAdapter(), DM5Adapter(), ManhuazhanAdapter(), MangaDexAdapter(), XKCDAdapter(), BaoziAdapter(), MangaBZAdapter(), ComicFuryAdapter(), QwantzAdapter(), CMSMangaAdapter(site: .duokan), CMSMangaAdapter(site: .fengche), McCMSAdapter(site: .seventySeven), McCMSAdapter(site: .haokan), HTMLTemplateAdapter(), JSONTemplateAdapter()] }
    public static func candidateAdapter(for source: Source) -> (any SourceAdapter)? {
        switch source.baseURL.host?.lowercased() {
        case "www.guazimanhua.com": GuaziAdapter()
        case "www.dm5.com": DM5Adapter()
        case "www.manhuazhan.com": ManhuazhanAdapter()
        case "mangadex.org", "www.mangadex.org": MangaDexAdapter()
        case "xkcd.com", "www.xkcd.com": XKCDAdapter()
        case "baozimh.org": BaoziAdapter()
        case "www.mangabz.com": MangaBZAdapter()
        case "comicfury.com": ComicFuryAdapter()
        case "www.qwantz.com": QwantzAdapter()
        case "www.duokanmh.com": CMSMangaAdapter(site: .duokan)
        case "www.fengchemh.com": CMSMangaAdapter(site: .fengche)
        case "www.77hh.net": McCMSAdapter(site: .seventySeven)
        case "www.haokantxt.com": McCMSAdapter(site: .haokan)
        default: nil
        }
    }
}

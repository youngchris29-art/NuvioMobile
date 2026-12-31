import Foundation
import SwiftUI
import SharedCore

/// Deep links into the app, launched by the Top Shelf extension (and any future external entry
/// points). Two forms, both on the `nuviotv://` scheme:
///
///   nuviotv://resume?videoId=…&type=…&title=…&parentMetaId=…&season=…&episode=…
///     → straight into the stream picker for that video (continue watching).
///
///   nuviotv://title?id=…&type=…&name=…&poster=…
///     → the title's Detail page (wrapped in its own NavigationStack).
enum DeepLink: Identifiable {
    case resume(type: String, videoId: String, title: String, parentMetaId: String, season: Int?, episode: Int?)
    case title(preview: MetaPreview)

    var id: String {
        switch self {
        case .resume(_, let videoId, _, _, _, _): return "resume:\(videoId)"
        case .title(let preview): return "title:\(preview.id)"
        }
    }

    /// `callbackScheme` is this install's own scheme (`AppCallbackScheme.value`, the plist's
    /// `$(PRODUCT_BUNDLE_IDENTIFIER)` entry); it is a parameter only so tests do not depend on the
    /// host bundle. Top Shelf keeps `nuviotv`.
    static func parse(_ url: URL, callbackScheme: String = AppCallbackScheme.value) -> DeepLink? {
        guard url.scheme == TopShelf.urlScheme || url.scheme?.lowercased() == callbackScheme.lowercased(),
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        else { return nil }
        var params: [String: String] = [:]
        for item in components.queryItems ?? [] {
            params[item.name] = item.value
        }
        // With custom schemes the action lands in `host` ("nuviotv://resume?…").
        switch url.host ?? components.path {
        case "resume":
            guard let videoId = params["videoId"], !videoId.isEmpty else { return nil }
            return .resume(
                type: params["type"] ?? "movie",
                videoId: videoId,
                title: params["title"] ?? "",
                parentMetaId: params["parentMetaId"] ?? videoId,
                season: params["season"].flatMap(Int.init),
                episode: params["episode"].flatMap(Int.init)
            )
        case "title":
            guard let id = params["id"], !id.isEmpty else { return nil }
            return .title(preview: titlePreview(id: id, type: params["type"], name: params["name"], poster: params["poster"]))
        default:
            return nil
        }
    }

    /// `parse`, then whose link it is: a resume link written for another profile (its `owner` is not
    /// `current`, the entered profile's `TopShelfOwner.tag`) opens the title's page, with this profile's
    /// own progress, never that profile's episode. A link without an owner works as before.
    static func resolve(_ url: URL, current: String?, callbackScheme: String = AppCallbackScheme.value) -> DeepLink? {
        let link = parse(url, callbackScheme: callbackScheme)
        guard case .resume(let type, _, let title, let parentMetaId, _, _)? = link,
              let owner = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.last(where: { $0.name == "owner" })?.value,
              owner != current
        else { return link }
        return .title(preview: titlePreview(id: parentMetaId, type: type, name: title, poster: nil))
    }

    private static func titlePreview(id: String, type: String?, name: String?, poster: String?) -> MetaPreview {
        MetaPreview(
            id: id,
            type: type ?? "movie",
            name: name ?? "",
            poster: poster,
            banner: nil,
            logo: nil,
            posterShape: PosterShape.poster,
            description: nil,
            releaseInfo: nil,
            rawReleaseDate: nil,
            popularity: nil,
            voteCount: nil,
            imdbRating: nil,
            genres: [],
            rawPosterUrl: nil,
            landscapePoster: nil,
            rawLandscapePosterUrl: nil,
            customPosterApplied: false
        )
    }
}

/// A deep link waiting for a profile. It is bound to the account it arrived under and opens at most
/// once, only in a session of that account: the check runs when it opens, so no order of auth, account
/// and entry updates can carry it into another account. Pure.
struct HeldLinkLatch: Equatable {
    private(set) var url: URL?
    /// nil: it arrived before any account was known (a cold launch, the session still being restored).
    private var account: String?
    private var signInStarted = false

    /// Holds `url`, replacing an earlier link. `accountKey` is `SessionKey.account` of the account
    /// published now. With no account and a sign-in already started this launch there is nobody the
    /// link could belong to, so nothing is held.
    mutating func hold(_ url: URL, accountKey: String) {
        let unowned = accountKey == SessionKey.account(nil)
        self.url = unowned && signInStarted ? nil : url
        account = unowned ? nil : accountKey
    }

    /// The person started a sign-in (guest, e-mail, sign-up, QR): what waited was not for them.
    mutating func userStartedSignIn() {
        signInStarted = true
        url = nil
    }

    /// The link to open now, once. Stays held while no session is entered or its identity is not open;
    /// a session of another account drops it.
    mutating func take(for session: SessionKey?, identityOpen: Bool) -> URL? {
        guard let held = url, let session, identityOpen else { return nil }
        url = nil
        return account == nil || account == session.account ? held : nil
    }
}

/// Full-screen host for a deep-linked Detail page. Owns its own NavigationStack (the tab stacks
/// aren't reachable from a cover) with the same destinations the tab roots register, so pushes
/// from Detail (posters, cast, studios) all resolve.
struct DeepLinkTitleView: View {
    let preview: MetaPreview

    var body: some View {
        NavigationStack {
            DetailView(preview: preview)
                .navigationDestination(for: TitleRoute.self) { route in
                    DetailView(preview: route.preview)
                }
                .navigationDestination(for: PersonRoute.self) { route in
                    PersonDetailView(personId: route.id, personName: route.name)
                }
                .navigationDestination(for: EntityRoute.self) { route in
                    EntityBrowseView(route: route)
                }
        }
    }
}

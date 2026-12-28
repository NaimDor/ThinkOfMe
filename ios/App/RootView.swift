import Core
import DesignSystem
import SwiftUI
import UserNotifications

enum Route: Hashable {
    case person(String)
    case wish(id: String, ownerId: String)
    case settings
}

/// What a sheet is currently showing.
enum SheetRoute: Identifiable {
    case editWish(id: String?, sharedURL: URL?)
    case join(code: String)

    var id: String {
        switch self {
        case .editWish(let id, let url): "edit-\(id ?? "new")-\(url?.absoluteString ?? "")"
        case .join(let code): "join-\(code)"
        }
    }
}

struct RootView: View {
    @Bindable var app: AppModel
    let services: AppServices
    @State private var explainingNotifications = false

    var body: some View {
        Group {
            switch app.gate {
            case .loading:
                AppColor.canvas.ignoresSafeArea()
            case .signedOut:
                SignInView(backend: app.backend, googleSignIn: services.googleSignIn)
                    .trackScreen("sign_in")
            case .needsProfile:
                OnboardingView(backend: app.backend) { app.profileSaved() }
                    .trackScreen("onboarding")
            case .ready:
                MainTabs(app: app, services: services)
                    .task { await prepareNotifications() }
                    .sheet(isPresented: $explainingNotifications, onDismiss: {
                        Task { await services.registerDevice(app.backend) }
                    }) {
                        NotificationsExplainer { explainingNotifications = false }
                            .presentationDetents([.height(380)])
                            .interactiveDismissDisabled()
                    }
            }
        }
        .animation(.easeInOut(duration: 0.3), value: app.gate)
        .task { app.start() }
        .onOpenURL { app.open($0) }
    }
}

extension RootView {
    /// Before iOS's own notification prompt (whose text can't be changed), say what the
    /// notifications are for. Shown once: iOS only asks while the choice is undecided.
    private func prepareNotifications() async {
        let status = await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
        guard status == .notDetermined, !services.storeScreenshots else {
            await services.registerDevice(app.backend)
            return
        }
        await services.ads.waitForConsent()
        explainingNotifications = true
    }
}

/// One button that leads to iOS's prompt (no way around it, as App Review requires).
struct NotificationsExplainer: View {
    let onContinue: () -> Void

    var body: some View {
        VStack(spacing: Space.m) {
            Image(systemName: "bell.badge.fill")
                .font(.system(size: 30, weight: .semibold))
                .foregroundStyle(AppColor.onAccent)
                .frame(width: 72, height: 72)
                .background(AppColor.accent, in: Circle())
                .accessibilityHidden(true)
            Text(L("notif_prompt_title")).textStyle(.title).foregroundStyle(AppColor.ink).multilineTextAlignment(.center)
            Text(L("notif_prompt_body")).textStyle(.body).foregroundStyle(AppColor.inkMuted).multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
            AppButton(L("onboarding_continue"), action: onContinue)
        }
        .padding(Space.l)
        .padding(.top, Space.s)
        .screenBackground()
    }
}

private enum TabID: Hashable { case home, myList, circles, dates }

struct MainTabs: View {
    @Bindable var app: AppModel
    let services: AppServices
    @State private var tab: TabID = .home
    @State private var homePath = NavigationPath()
    @State private var listPath = NavigationPath()
    @State private var circlesPath = NavigationPath()
    @State private var datesPath = NavigationPath()
    @State private var sheet: SheetRoute?

    private var backend: any Backend { app.backend }

    var body: some View {
        TabView(selection: $tab) {
            Tab(L("tab_home"), systemImage: "house", value: .home) {
                NavigationStack(path: $homePath) {
                    HomeView(
                        model: HomeModel(backend: backend),
                        openPerson: { homePath.append(Route.person($0)) },
                        openSettings: { homePath.append(Route.settings) },
                        createCircle: { tab = .circles },
                        // The store screenshots show the app as people use it, without the demo-mode note.
                        isDemo: backend.isDemo && !services.storeScreenshots
                    )
                    .trackScreen("home")
                    .toolbar { addButton }
                    .destinations(backend: backend, path: $homePath, sheet: $sheet, privacyOptions: services.privacyOptions)
                }
            }
            Tab(L("tab_my_list"), systemImage: "heart", value: .myList) {
                NavigationStack(path: $listPath) {
                    MyListView(model: MyListModel(backend: backend), openWish: { listPath.append(Route.wish(id: $0.id, ownerId: $0.ownerId)) }, addWish: add)
                        .trackScreen("my_list")
                        .destinations(backend: backend, path: $listPath, sheet: $sheet, privacyOptions: services.privacyOptions)
                }
            }
            Tab(L("tab_circles"), systemImage: "person.2", value: .circles) {
                NavigationStack(path: $circlesPath) {
                    CirclesView(model: CirclesModel(backend: backend), openPerson: { circlesPath.append(Route.person($0)) }, join: { sheet = .join(code: $0) })
                        .trackScreen("circles")
                        .destinations(backend: backend, path: $circlesPath, sheet: $sheet, privacyOptions: services.privacyOptions)
                }
            }
            Tab(L("tab_dates"), systemImage: "calendar", value: .dates) {
                NavigationStack(path: $datesPath) {
                    OccasionsView(model: OccasionsModel(backend: backend), openPerson: { datesPath.append(Route.person($0)) })
                        .trackScreen("dates")
                        .destinations(backend: backend, path: $datesPath, sheet: $sheet, privacyOptions: services.privacyOptions)
                }
            }
        }
        .tint(AppColor.accentText)
        .sheet(item: $sheet) { route in
            switch route {
            case .editWish(let id, let url):
                EditWishView(model: EditWishModel(backend: backend, wishId: id, sharedURL: url))
                    .trackScreen(id == nil ? "add_wish" : "edit_wish")
            case .join(let code):
                JoinView(model: JoinModel(backend: backend, code: code))
                    .trackScreen("join")
            }
        }
        .onChange(of: app.incoming, initial: true) { _, link in
            guard let link else { return }
            route(link)
            app.incoming = nil
        }
        .onChange(of: PushRouter.shared.pending, initial: true) { _, link in
            guard let link else { return }
            route(link)
            PushRouter.shared.pending = nil
        }
    }

    private func add() { sheet = .editWish(id: nil, sharedURL: nil) }

    private func route(_ link: IncomingLink) {
        switch link {
        case .invite(let code): sheet = .join(code: code)
        case .sharedURL(let url): sheet = .editWish(id: nil, sharedURL: url)
        case .person(let id):
            tab = .home
            homePath = NavigationPath()
            homePath.append(Route.person(id))
        case .wish(let id, let ownerId):
            tab = .home
            homePath = NavigationPath()
            homePath.append(Route.person(ownerId))
            homePath.append(Route.wish(id: id, ownerId: ownerId))
        case .tab(let name):
            tab = switch name {
            case "myList": .myList
            case "dates": .dates
            case "circles": .circles
            default: .home
            }
        }
    }

    @ToolbarContentBuilder
    private var addButton: some ToolbarContent {
        ToolbarItem(placement: .topBarTrailing) {
            Button(action: add) { Image(systemName: "plus") }.accessibilityLabel(L("action_add_wish"))
        }
    }
}

private extension View {
    func destinations(backend: any Backend, path: Binding<NavigationPath>, sheet: Binding<SheetRoute?>, privacyOptions: (() -> Void)?) -> some View {
        navigationDestination(for: Route.self) { route in
            switch route {
            case .person(let id):
                PersonView(
                    model: PersonModel(backend: backend, personId: id),
                    openWish: { path.wrappedValue.append(Route.wish(id: $0.id, ownerId: $0.ownerId)) },
                    addWish: { sheet.wrappedValue = .editWish(id: nil, sharedURL: nil) }
                )
                .trackScreen("person")
            case .wish(let id, let ownerId):
                WishDetailView(model: WishModel(backend: backend, wishId: id, ownerId: ownerId)) { wish in
                    sheet.wrappedValue = .editWish(id: wish.id, sharedURL: nil)
                }
                .trackScreen("wish")
            case .settings:
                SettingsView(backend: backend, privacyOptions: privacyOptions)
                    .trackScreen("settings")
            }
        }
    }
}

import SwiftUI
import UIKit

/// "Now" for what counts days ("12 days left"), the date line and the greeting. It moves on when
/// the app comes back to the foreground and at midnight (iOS's significant time change), so those
/// don't stay stale after the app sat in the background overnight. Screens that read it re-render
/// when it moves.
@MainActor
@Observable
final class AppClock {
    static let shared = AppClock()

    private(set) var now = Date.now

    private init() {
        for name in [UIApplication.willEnterForegroundNotification, UIApplication.significantTimeChangeNotification] {
            NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated { self?.now = .now }
            }
        }
    }
}

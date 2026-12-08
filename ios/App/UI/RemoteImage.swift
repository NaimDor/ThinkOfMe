import DesignSystem
import ImageIO
import SwiftUI
import UIKit

/// A photo from the web that loads once and then stays: decoded at the size it is shown, kept in
/// memory while the app runs and on disk between launches. (AsyncImage starts over each time a
/// view comes back, so scrolling back or reopening a screen flashed the placeholder and downloaded
/// the photo again.) Nothing is drawn until the photo is ready; then it fades in, on a plain
/// surface so a cut-out product shot never shows the placeholder through it.
struct RemoteImage: View {
    let url: URL
    /// Longest side, in pixels, the photo is decoded at.
    var maxPixelSize: CGFloat = 900
    @State private var loaded: Loaded?

    private struct Loaded {
        let url: URL
        let image: UIImage
    }

    var body: some View {
        let image = loaded.flatMap { $0.url == url ? $0.image : nil } ?? PhotoCache.shared.cached(url, maxPixelSize: maxPixelSize)
        Color.clear
            .overlay {
                if let image {
                    Image(uiImage: image)
                        .resizable()
                        .scaledToFill()
                        .background(AppColor.surfaceMuted)
                        .transition(.opacity)
                }
            }
            .task(id: url) {
                guard image == nil, let fresh = await PhotoCache.shared.load(url, maxPixelSize: maxPixelSize) else { return }
                withAnimation(.easeOut(duration: 0.25)) { loaded = Loaded(url: url, image: fresh) }
            }
    }
}

/// Decoded photos by address and size. The system empties it when memory runs low.
final class PhotoCache: @unchecked Sendable {
    static let shared = PhotoCache()

    private let memory: NSCache<NSString, UIImage> = {
        let cache = NSCache<NSString, UIImage>()
        cache.totalCostLimit = 96 * 1_024 * 1_024
        return cache
    }()

    /// Photos and link previews are downloaded copies; this keeps them on disk between launches.
    static func configureDiskCache() {
        URLCache.shared.memoryCapacity = max(URLCache.shared.memoryCapacity, 16 * 1_024 * 1_024)
        URLCache.shared.diskCapacity = max(URLCache.shared.diskCapacity, 200 * 1_024 * 1_024)
    }

    func cached(_ url: URL, maxPixelSize: CGFloat) -> UIImage? {
        memory.object(forKey: Self.key(url, maxPixelSize))
    }

    func load(_ url: URL, maxPixelSize: CGFloat) async -> UIImage? {
        if let hit = cached(url, maxPixelSize: maxPixelSize) { return hit }
        // A photo's address never points at anything else (every upload gets a new name), so a
        // copy on disk is right however old it is.
        let request = URLRequest(url: url, cachePolicy: .returnCacheDataElseLoad)
        let result = try? await URLSession.shared.data(for: request)
        guard let data = result?.0, let response = result?.1 else { return nil }
        let succeeded = (response as? HTTPURLResponse).map { (200..<300).contains($0.statusCode) } ?? true
        guard succeeded, let image = await Self.decode(data, maxPixelSize: maxPixelSize) else {
            // Never keep an error page or a broken file in place of the photo.
            URLCache.shared.removeCachedResponse(for: request)
            return nil
        }
        let cost = image.cgImage.map { $0.bytesPerRow * $0.height } ?? data.count
        memory.setObject(image, forKey: Self.key(url, maxPixelSize), cost: cost)
        return image
    }

    private static func key(_ url: URL, _ maxPixelSize: CGFloat) -> NSString {
        "\(Int(maxPixelSize))|\(url.absoluteString)" as NSString
    }

    /// Decodes straight to the size needed, off the main thread, so scrolling stays smooth.
    private static func decode(_ data: Data, maxPixelSize: CGFloat) async -> UIImage? {
        await Task.detached(priority: .userInitiated) { () -> UIImage? in
            let sourceOptions = [kCGImageSourceShouldCache: false] as CFDictionary
            guard let source = CGImageSourceCreateWithData(data as CFData, sourceOptions) else { return nil }
            let options = [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceShouldCacheImmediately: true,
                kCGImageSourceThumbnailMaxPixelSize: maxPixelSize,
            ] as CFDictionary
            guard let thumbnail = CGImageSourceCreateThumbnailAtIndex(source, 0, options) else { return nil }
            return UIImage(cgImage: thumbnail)
        }.value
    }
}

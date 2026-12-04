#if canImport(UIKit)
import UIKit

extension UIImage {
    /// The centre square of a cover that is not square.
    ///
    /// CarPlay and the lock screen crop a wide cover at its edge: a YouTube-only
    /// song's cover is its 16:9 video thumbnail, which showed cut off on the right
    /// in CarPlay's Now Playing (Lyra ticket-0397). Square covers come back as is.
    func squareCropped() -> UIImage {
        guard let cgImage = cgImage else { return self }
        let width = cgImage.width
        let height = cgImage.height
        guard abs(width - height) > 2 else { return self }
        let side = min(width, height)
        let rect = CGRect(x: (width - side) / 2, y: (height - side) / 2, width: side, height: side)
        guard let cropped = cgImage.cropping(to: rect) else { return self }
        return UIImage(cgImage: cropped, scale: scale, orientation: imageOrientation)
    }
}
#endif

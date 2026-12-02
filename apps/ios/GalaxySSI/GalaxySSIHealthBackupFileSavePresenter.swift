import SwiftUI
import UIKit

@MainActor
struct GalaxySSIHealthBackupFileSavePresenter: View {
  let attempt: GalaxySSIHealthBackupOperation.Request
  let snapshot: GalaxySSIHealthBackupFileSnapshot
  @Binding var exporting: Bool
  let completed: @MainActor (GalaxySSIHealthBackupOperation.Request, Result<URL, Error>) -> Void
  @State private var resolved = false

  var body: some View {
    Color.clear.frame(width: 0, height: 0)
      .sheet(isPresented: $exporting, onDismiss: { finish(.failure(CancellationError())) }) {
        Picker(snapshot: snapshot, completed: finish)
      }
  }

  private func finish(_ result: Result<URL, Error>) {
    guard !resolved else { return }
    resolved = true; exporting = false
    completed(attempt, result)
  }

  @MainActor private struct Picker: UIViewControllerRepresentable {
    let snapshot: GalaxySSIHealthBackupFileSnapshot
    let completed: @MainActor (Result<URL, Error>) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(snapshot: snapshot, completed: completed) }
    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
      let controller = UIDocumentPickerViewController(forExporting: [snapshot.file], asCopy: true)
      controller.delegate = context.coordinator
      return controller
    }
    func updateUIViewController(_ controller: UIDocumentPickerViewController, context: Context) {}

    @MainActor final class Coordinator: NSObject, UIDocumentPickerDelegate {
      // The system may still be reading the source after the host view retires.
      private let snapshot: GalaxySSIHealthBackupFileSnapshot
      private let completed: @MainActor (Result<URL, Error>) -> Void
      private var resolved = false

      init(snapshot: GalaxySSIHealthBackupFileSnapshot, completed: @escaping @MainActor (Result<URL, Error>) -> Void) {
        self.snapshot = snapshot; self.completed = completed
      }

      func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard urls.count == 1, let url = urls.first else {
          finish(.failure(CocoaError(.fileReadUnknown)))
          return
        }
        finish(.success(url))
      }

      func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        finish(.failure(CancellationError()))
      }

      private func finish(_ result: Result<URL, Error>) {
        guard !resolved else { return }
        resolved = true
        withExtendedLifetime(snapshot) { completed(result) }
      }
    }
  }
}

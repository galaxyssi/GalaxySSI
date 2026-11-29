import SwiftUI

@MainActor
struct GalaxySSIHealthTablePreviewStatus: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  let sample: GalaxySSIHealthTableSourceSample

  var body: some View {
    if !sample.rows.isEmpty {
      Text(summary).font(.footnote).foregroundColor(.secondary)
    }
  }

  private var summary: String {
    let key = sample.moreRows ? "preview_first_rows" : "preview_rows"
    let fallback = sample.moreRows ? "First %lld rows · Read only" : "%lld rows · Read only"
    let rows = String(format: localized(key, fallback), Int64(sample.rows.count))
    guard sample.columnsClipped else { return rows }
    return rows + " · " + String(format: localized("preview_columns", "First %lld columns"), Int64(sample.headers.count))
  }

  private func localized(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.table_source." + key, fallback: fallback, language: language)
  }
}

@MainActor
struct GalaxySSIHealthTablePreviewGrid: View {
  @Environment(\.galaxySSIInterfaceLanguage) private var language
  @Environment(\.scenePhase) private var scene
  let sample: GalaxySSIHealthTableSourceSample
  @State private var selected: Cell?
  @State private var contentHeight: CGFloat = 44

  private struct Cell: Identifiable {
    let id = UUID()
    let title: String
    let text: String
  }

  var body: some View {
    if sample.rows.isEmpty {
      Text(t("empty_source", "No preview rows")).foregroundColor(.secondary)
    } else {
    ScrollView([.horizontal, .vertical]) {
      VStack(spacing: 0) {
        HStack(spacing: 0) {
          header("#", width: 62)
          ForEach(sample.headers.indices, id: \.self) { column in
            header(sample.columnTitle(column), width: CGFloat(sample.columnWidth(column)))
          }
        }
        .background(Color(UIColor.systemGroupedBackground))
        ForEach(sample.rows.indices, id: \.self) { row in
          HStack(alignment: .top, spacing: 0) {
            Text(String(sample.rowNumbers[row])).font(.system(size: 14, design: .monospaced))
              .padding(.horizontal, 10).padding(.vertical, 8)
              .frame(width: 62).frame(minHeight: 44, alignment: .topLeading)
            ForEach(sample.headers.indices, id: \.self) { column in
              let text = sample.rows[row][column]
              Button {
                guard scene == .active, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
                selected = Cell(title: t("json_value", "Value"), text: text)
              } label: {
                Text(text)
                  .font(.system(size: 14, design: .monospaced)).foregroundColor(.primary)
                  .lineLimit(3).multilineTextAlignment(.leading)
                  .padding(.horizontal, 10).padding(.vertical, 8)
                  .frame(width: CGFloat(sample.columnWidth(column)), alignment: .leading)
                  .frame(minHeight: 44, alignment: .topLeading)
                  .contentShape(Rectangle())
              }
              .buttonStyle(.plain).disabled(text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
              .accessibilityLabel(String(sample.rowNumbers[row]) + ", " + String(column + 1) + ": " +
                (text.isEmpty ? t("empty_cell", "Empty") : text))
            }
          }
          .background(Color(row.isMultiple(of: 2) ? UIColor.secondarySystemGroupedBackground : UIColor.systemGroupedBackground))
          .overlay(alignment: .bottom) { Rectangle().fill(Color.secondary.opacity(0.15)).frame(height: 0.5) }
        }
      }
      .textSelection(.disabled)
      .background(GeometryReader { geometry in
        Color.clear.preference(key: TablePreviewHeight.self, value: geometry.size.height)
      })
    }
    .frame(height: contentHeight)
    .onPreferenceChange(TablePreviewHeight.self) { height in
      guard height.isFinite, height > 0 else { return }
      let bounded = min(480, max(44, height))
      if abs(contentHeight - bounded) > 0.5 { contentHeight = bounded }
    }
    .sheet(item: $selected) { cell in
      if scene == .active {
        NavigationView {
          ScrollView { Text(cell.text).textSelection(.disabled).frame(maxWidth: .infinity, alignment: .leading).padding() }
            .navigationTitle(cell.title)
            .toolbar {
              ToolbarItem(placement: .confirmationAction) {
                Button { selected = nil } label: { Image(systemName: "xmark") }
                  .accessibilityLabel(t("close_cell", "Close cell"))
              }
            }
        }
        .navigationViewStyle(.stack)
      }
    }
    .onChange(of: scene) { if $0 != .active { selected = nil } }
    .onDisappear { selected = nil }
    .onReceive(NotificationCenter.default.publisher(for: .galaxySSIRuntimePlaintextWillClear)) { _ in selected = nil }
    }
  }

  private func header(_ title: String, width: CGFloat) -> some View {
    Text(title).font(.system(size: 14, weight: .bold)).lineLimit(3)
      .padding(.horizontal, 10).padding(.vertical, 8)
      .frame(width: width, alignment: .leading).frame(minHeight: 44, alignment: .topLeading)
  }

  private func t(_ key: String, _ fallback: String) -> String {
    GalaxySSILocalization.string("galaxyssi.health.table_source." + key, fallback: fallback, language: language)
  }
}

private struct TablePreviewHeight: PreferenceKey {
  static var defaultValue: CGFloat { 0 }
  static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) { value = max(value, nextValue()) }
}

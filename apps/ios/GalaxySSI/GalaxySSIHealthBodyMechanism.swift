import SwiftUI

enum GalaxySSIHealthBodyMechanism {
  struct Frame: Equatable { let step: Int; let fraction: Double }
  struct Edge: Equatable { let from: Int; let to: Int; let tone: String }
  struct Track { let start: CGPoint; let end: CGPoint; let direction: CGVector }

  static func frame(_ position: Double, steps: Int) -> Frame {
    precondition(steps > 0)
    let progress = position.isFinite ? min(Double(steps), max(0, position)) : 0
    let index = min(steps - 1, Int(progress))
    return .init(step: index, fraction: progress - Double(index))
  }

  static func jump(_ position: Double, steps: Int, delta: Int) -> Double {
    Double(min(steps - 1, max(0, frame(position, steps: steps).step + delta))) + 0.25
  }

  static func advance(_ initial: Double, elapsed: Double, steps: Int, slow: Bool) -> Double {
    let start = initial.isFinite ? min(Double(steps), max(0, initial)) : 0
    let elapsed = elapsed.isFinite ? max(0, elapsed) : 0
    return min(Double(steps), start + elapsed / (slow ? 4.7 : 2.35))
  }

  static func edges(_ lesson: BodyLesson) -> [Edge] {
    let tones: [String]
    switch lesson.key {
    case "circ": tones = ["return", "oxygen", "oxygen", "return"]
    case "breath": tones = ["flow", "oxygen", "return", "return"]
    case "metabolic": tones = ["flow", "energy", "energy"]
    case "nerve": tones = ["signal", "signal", "energy"]
    case "digest": tones = ["flow", "energy", "oxygen"]
    case "kidney": tones = ["flow", "oxygen", "oxygen", "return"]
    default: tones = ["oxygen", "oxygen"]
    }
    return (0..<lesson.stepCount).map { index in
      let edge = lesson.edge(index)
      // Lesson topology is fixed teaching content, never patient data.
      let from = lesson.nodes.firstIndex(of: edge.0)!, to = lesson.nodes.firstIndex(of: edge.1)!
      return Edge(from: from, to: to, tone: tones[index])
    }
  }

  static func points(count: Int, size: CGSize) -> [CGPoint] {
    let columns: [CGFloat] = count == 3 ? [0.18, 0.50, 0.82] : [0.22, 0.78, 0.78, 0.22]
    let rows: [CGFloat] = count == 3 ? [0.44, 0.44, 0.44] : [0.29, 0.29, 0.71, 0.71]
    return (0..<count).map { CGPoint(x: columns[$0] * size.width, y: rows[$0] * size.height) }
  }

  static func radius(_ size: CGSize) -> CGFloat { min(27, min(size.width / 11, size.height / 7)) }

  static func tracks(_ edges: [Edge], points: [CGPoint], radius: CGFloat) -> [Track] {
    edges.map { edge in
      let a = points[edge.from], b = points[edge.to]
      let length = max(0.001, hypot(b.x - a.x, b.y - a.y))
      let dx = (b.x - a.x) / length, dy = (b.y - a.y) / length
      let offset = edges.contains { $0.from == edge.to && $0.to == edge.from } ? radius * 0.24 : 0
      let gap = radius + 4
      return Track(start: .init(x: a.x + dx * gap - dy * offset, y: a.y + dy * gap + dx * offset),
        end: .init(x: b.x - dx * gap - dy * offset, y: b.y - dy * gap + dx * offset),
        direction: .init(dx: dx, dy: dy))
    }
  }
}

struct GalaxySSIHealthBodyMechanismDiagram: View {
  private typealias Model = GalaxySSIHealthBodyMechanism
  @Environment(\.colorScheme) private var scheme
  let lesson: BodyLesson
  let position: Double
  let label: (String) -> String

  var body: some View {
    let edges = Model.edges(lesson), frame = Model.frame(position, steps: edges.count)
    let active = edges[frame.step], color = tone(active.tone)
    GeometryReader { proxy in
      let points = Model.points(count: lesson.nodes.count, size: proxy.size)
      let radius = Model.radius(proxy.size)
      let tracks = Model.tracks(edges, points: points, radius: radius)
      ZStack(alignment: .topLeading) {
        Canvas { context, _ in
          for (index, track) in tracks.enumerated() {
            let selected = index == frame.step, size: CGFloat = selected ? 7 : 5
            var path = Path()
            path.move(to: track.start); path.addLine(to: track.end)
            let back = CGPoint(x: track.end.x - track.direction.dx * size, y: track.end.y - track.direction.dy * size)
            path.move(to: .init(x: back.x + track.direction.dy * size * 0.55, y: back.y - track.direction.dx * size * 0.55))
            path.addLine(to: track.end)
            path.addLine(to: .init(x: back.x - track.direction.dy * size * 0.55, y: back.y + track.direction.dx * size * 0.55))
            context.stroke(path, with: .color(selected ? color : muted),
              style: StrokeStyle(lineWidth: selected ? 2.8 : 1.3, lineCap: .round, lineJoin: .round))
          }
          let track = tracks[frame.step]
          for index in (0...2).reversed() {
            let fraction = CGFloat(min(0.92, max(0.02, 0.10 + 0.80 * frame.fraction - 0.085 * Double(index))))
            let x = track.start.x + (track.end.x - track.start.x) * fraction
            let y = track.start.y + (track.end.y - track.start.y) * fraction
            let r = CGFloat(5.2 - Double(index) * 1.2)
            context.fill(Path(ellipseIn: .init(x: x - r, y: y - r, width: 2 * r, height: 2 * r)),
              with: .color(color.opacity(Double(255 - 78 * index) / 255)))
          }
          for (index, point) in points.enumerated() {
            let selected = index == active.from || index == active.to
            let circle = Path(ellipseIn: .init(x: point.x - radius, y: point.y - radius, width: 2 * radius, height: 2 * radius))
            context.fill(circle, with: .color(selected ? color.opacity(scheme == .dark ? 0.22 : 0.13) : inactive))
            context.stroke(circle, with: .color(selected ? color : muted), lineWidth: selected ? 2.1 : 1.2)
          }
        }
        ForEach(lesson.nodes.indices, id: \.self) { index in
          let point = points[index], selected = index == active.from || index == active.to
          Image(systemName: glyph(lesson.nodes[index]))
            .font(.system(size: 22)).foregroundColor(selected ? color : .primary)
            .frame(width: 2 * radius, height: 2 * radius).position(point)
          Text(label(lesson.nodes[index])).font(.system(size: 13, weight: selected ? .bold : .regular))
            .multilineTextAlignment(.center).lineLimit(2).minimumScaleFactor(0.65)
            .frame(width: proxy.size.width * (points.count == 3 ? 0.29 : 0.38), height: 38)
            .position(x: point.x, y: point.y + (points.count == 4 && index < 2 ? -1 : 1) * (radius + 25))
        }
      }
    }
    .accessibilityElement(children: .ignore)
    .accessibilityLabel(Text(lesson.nodes.map(label).joined(separator: ", ")))
    .accessibilityValue(Text(label(lesson.nodes[active.from]) + " \u{2192} " + label(lesson.nodes[active.to])))
  }

  private var muted: Color { scheme == .dark ? Color(red: 0.337, green: 0.392, blue: 0.412) : Color(red: 0.682, green: 0.749, blue: 0.729) }
  private var inactive: Color { scheme == .dark ? Color(red: 0.149, green: 0.208, blue: 0.2) : Color(red: 0.976, green: 0.992, blue: 0.984) }
  private func tone(_ name: String) -> Color {
    let colors: [String: (UInt32, UInt32)] = ["flow": (0x16846d, 0x63dbc0), "oxygen": (0xbb5044, 0xffa499),
      "return": (0x3f71a9, 0x8fbbff), "signal": (0x7658a7, 0xd1b7ff), "energy": (0xa16a17, 0xf1c175)]
    let pair = colors[name] ?? colors["flow"]!, value = scheme == .dark ? pair.1 : pair.0
    return Color(red: Double((value >> 16) & 255) / 255, green: Double((value >> 8) & 255) / 255, blue: Double(value & 255) / 255)
  }

  private func glyph(_ node: String) -> String {
    switch node {
    case "right_heart", "left_heart": return "heart"
    case "lungs", "alveoli": return "lungs"
    case "air", "breath_out": return "wind"
    case "cell_body", "axon": return "brain"
    case "nutrients", "mouth": return "fork.knife"
    case "glomerulus", "urine", "stomach", "intestine": return "line.3.horizontal.decrease"
    case "hemoglobin", "atp", "synapse": return "circle.grid.3x1"
    case "body_tissues", "cell_work", "circulation", "tubule": return "circle.grid.2x2"
    default: return "circle.dashed.inset.filled"
    }
  }
}

import XCTest
@testable import GalaxySSI

final class GalaxySSIHealthBodyMechanismTests: XCTestCase {
  typealias Model = GalaxySSIHealthBodyMechanism

  func testEveryLessonKeepsAllNodesAndDirectedEdges() {
    let expected = [[0, 1, 1, 2, 2, 3, 3, 0], [0, 1, 1, 2, 2, 1, 1, 3],
      [0, 1, 1, 2, 2, 3], [0, 1, 1, 2, 2, 3], [0, 1, 1, 2, 2, 3], [0, 1, 1, 2, 2, 0, 2, 3]]
    for (index, lesson) in BodyLesson.topics.enumerated() {
      let edges = Model.edges(lesson)
      XCTAssertEqual(edges.flatMap { [$0.from, $0.to] }, expected[index])
      XCTAssertEqual(Set(edges.flatMap { [$0.from, $0.to] }), Set(lesson.nodes.indices))
    }
    XCTAssertEqual(Model.edges(.oxygen).flatMap { [$0.from, $0.to] }, [0, 1, 1, 2])
    XCTAssertEqual(Model.edges(BodyLesson.topics[0]).map(\.tone), ["return", "oxygen", "oxygen", "return"])
  }

  func testFrameBoundariesAndManualNavigationMatchAndroid() {
    XCTAssertEqual(Model.frame(.nan, steps: 4), .init(step: 0, fraction: 0))
    XCTAssertEqual(Model.frame(-1, steps: 4), .init(step: 0, fraction: 0))
    XCTAssertEqual(Model.frame(1.75, steps: 4), .init(step: 1, fraction: 0.75))
    XCTAssertEqual(Model.frame(4, steps: 4), .init(step: 3, fraction: 1))
    XCTAssertEqual(Model.frame(100, steps: 4), .init(step: 3, fraction: 1))
    XCTAssertEqual(Model.jump(1.75, steps: 4, delta: 1), 2.25)
    XCTAssertEqual(Model.jump(0, steps: 4, delta: -1), 0.25)
    XCTAssertEqual(Model.jump(4, steps: 4, delta: 1), 3.25)
  }

  func testPlaybackPreservesFractionAndSlowModeDoublesDuration() {
    XCTAssertEqual(Model.advance(0.25, elapsed: 2.35, steps: 4, slow: false), 1.25, accuracy: 0.0001)
    XCTAssertEqual(Model.advance(0.25, elapsed: 4.7, steps: 4, slow: true), 1.25, accuracy: 0.0001)
    XCTAssertEqual(Model.advance(1.75, elapsed: 0, steps: 4, slow: true), 1.75)
    XCTAssertEqual(Model.advance(1.75, elapsed: -10, steps: 4, slow: false), 1.75)
    XCTAssertEqual(Model.advance(0, elapsed: 100, steps: 4, slow: false), 4)
  }

  func testOppositeArrowsAreSeparatedAndNodesRemainInBounds() {
    for width: CGFloat in [240, 320, 600] {
      let size = CGSize(width: width, height: 252), radius = Model.radius(size)
      for lesson in BodyLesson.topics + [.oxygen] {
        let points = Model.points(count: lesson.nodes.count, size: size)
        let tracks = Model.tracks(Model.edges(lesson), points: points, radius: radius)
        XCTAssertEqual(tracks.count, lesson.stepCount)
        for point in points {
          XCTAssertGreaterThan(point.x - radius, 0)
          XCTAssertLessThan(point.x + radius, width)
        }
        XCTAssertTrue(tracks.allSatisfy { $0.start.x.isFinite && $0.end.y.isFinite })
      }
      let breathing = BodyLesson.topics[1]
      let tracks = Model.tracks(Model.edges(breathing), points: Model.points(count: 4, size: size), radius: radius)
      XCTAssertNotEqual(tracks[1].start.x, tracks[2].end.x)
    }
  }
}

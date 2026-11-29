import XCTest
@testable import GalaxySSI

extension GalaxySSIStoreTests {
  func testStaticWebFetchRejectsNonPublicIPv6BeforeTransport() throws {
    final class NoNetwork: AgentIOSURLSessionWebTransporting {
      var calls = 0
      func execute(_ request: AgentIOSURLSessionWebRequest) throws -> AgentIOSURLSessionWebResponse {
        calls += 1
        throw URLError(.badURL)
      }
    }
    let transport = NoNetwork()
    let provider = AgentIOSURLSessionWebMediaToolProvider(transport: transport, sourceHealthStore: nil, nowMillis: { 1_000 })
    let registry = try AgentNativeToolRegistry().registerExecutables(
      AgentPhoneNativeToolCatalog.webMediaExecutableDefinitions(provider: provider))
    let context = AgentNativeToolInvocationContext(
      grantedPermissions: [AgentIOSWebMediaNativeToolCatalog.publicHttpsNetworkPermission],
      grantedConsents: [AgentIOSWebMediaNativeToolCatalog.publicWebConsent])
    for host in ["fe90::1", "fec0::1", "ff02::1", "0:0:0:0:0:0:0:1", "::ffff:7f00:1", "64:ff9b::a00:1"] {
      let result = registry.invoke(AgentIOSWebMediaNativeToolCatalog.webFetch,
        input: ["url": .string("https://[\(host)]/private")], context: context,
        hooks: AgentNativeToolInvocationHooks(nowMillis: { 1_000 }))
      XCTAssertFalse(result.isSuccess, host)
      XCTAssertEqual(result.error?.code, "local_host_blocked", host)
      XCTAssertEqual(transport.calls, 0, host)
    }
  }

  func testImageFusionUsesReferenceLogisticWeightsAndTitleSpecificity() {
    XCTAssertEqual(AgentIOSImageSearchFusion.rankerScore(Array(repeating: 0, count: 9)), 0.24048908305088898, accuracy: 1e-12)
    XCTAssertEqual(AgentIOSImageSearchFusion.rankerScore(Array(repeating: 1, count: 9)), 0.9986414800495711, accuracy: 1e-12)
    let unrelated = imageFusionHit("Unrelated picture", page: "a", image: "a",
      excerpt: String(repeating: "alpha beta ", count: 100))
    let subject = imageFusionHit("alpha beta", page: "b", image: "b")
    let result = AgentIOSImageSearchFusion.fuse(query: "alpha beta",
      groups: [.init(sourceID: "sogou_image", results: [unrelated, subject], weight: 1.2, authority: 0.75)], limit: 2)
    XCTAssertEqual(result.first?.title, "alpha beta")
  }

  func testImageFusionDiversifiesCanonicalSourcePagesBeforeLimitWithoutRewritingMediaURLs() {
    var first = imageFusionHit("alpha", page: "page", image: "one")
    let signed = "https://images.test/one.jpg?sig=x%2By&utm_source=first"
    first.image?["url"] = .string(signed)
    let second = imageFusionHit("alpha", page: "page?utm_source=duplicate", image: "two")
    let third = imageFusionHit("alpha", page: "other", image: "three")
    let result = AgentIOSImageSearchFusion.fuse(query: "alpha",
      groups: [.init(sourceID: "sogou_image", results: [first, second, third], weight: 1.2, authority: 0.75)], limit: 2)
    XCTAssertEqual(result.map(\.url), [first.url, third.url])
    XCTAssertEqual(result.first?.image?["url"], .string(signed))
    XCTAssertEqual(AgentIOSImageSearchFusion.fuse(query: "alpha",
      groups: [.init(sourceID: "same", results: [first, second])], limit: 0), [])
  }

  func testImageFusionMergesImageIdentityAcrossSourcesAndRetainsFirstSourceAndMissingDimensions() {
    let first = imageFusionHit("alpha", page: "first", image: "same")
    var next = imageFusionHit("alpha beta", page: "second", image: "same")
    next.image?["width"] = .int(640)
    next.image?["height"] = .int(480)
    next.image?["thumbnail_url"] = .string("https://images.test/preview.jpg")
    next.image?["url"] = .string("https://images.test/same.jpg?utm_source=duplicate")
    let result = AgentIOSImageSearchFusion.fuse(query: "alpha beta",
      groups: [.init(sourceID: "first-engine", results: [first]), .init(sourceID: "second-engine", results: [next])], limit: 8)
    XCTAssertEqual(result.count, 1)
    XCTAssertEqual(result.first?.title, "alpha beta")
    XCTAssertEqual(result.first?.url, first.url)
    XCTAssertEqual(result.first?.image?["width"], .int(640))
    XCTAssertEqual(result.first?.image?["height"], .int(480))
    XCTAssertEqual(result.first?.image?["thumbnail_url"], .string("https://images.test/preview.jpg"))
  }

  func testImageSearchRanksCandidatesBeyondRequestedPrefixThroughActualRegistry() throws {
    final class Images: AgentIOSURLSessionWebTransporting {
      func execute(_ request: AgentIOSURLSessionWebRequest) throws -> AgentIOSURLSessionWebResponse {
        let rows: [[String: Any]] = (0..<5).map { index in
          ["title": index == 4 ? "alpha beta" : "Other picture \(index)",
           "url": "https://sources.test/page-\(index)", "oriPicUrl": "https://images.test/\(index).jpg"]
        }
        let body = try JSONSerialization.data(withJSONObject: ["searchList": ["searchList": rows]], options: [.sortedKeys])
        let html = "<script>window.__INITIAL_STATE__=" + String(decoding: body, as: UTF8.self) + ";</script>"
        return AgentIOSURLSessionWebResponse(statusCode: 200, finalURL: request.url,
          headers: ["content-type": "text/html; charset=utf-8"], body: Data(html.utf8), retrievedAtEpochMillis: 1100)
      }
    }
    let media = AgentIOSURLSessionWebMediaToolProvider(transport: Images(), sourceHealthStore: nil, nowMillis: { 1000 })
    let provider = AgentIOSURLSessionWebIntelligenceProvider(webMediaProvider: media, nowMillis: { 1200 })
    let registry = try AgentNativeToolRegistry().registerExecutables(
      AgentPhoneNativeToolCatalog.webIntelligenceExecutableDefinitions(provider: provider))
    let result = registry.invoke(AgentIOSWebIntelligenceNativeToolCatalog.search,
      input: ["query": .string("alpha beta"), "limit": .int(2), "verticals": .array([.string("image")]), "engines": .array([.string("sogou_image")])],
      context: AgentNativeToolInvocationContext(invocationId: "image-fusion",
        grantedPermissions: [AgentIOSWebIntelligenceNativeToolCatalog.networkPermission],
        grantedConsents: [AgentIOSWebIntelligenceNativeToolCatalog.publicWebConsent]),
      hooks: AgentNativeToolInvocationHooks(nowMillis: { 1000 }))
    XCTAssertTrue(result.isSuccess, result.error?.message ?? "")
    XCTAssertEqual(result.output["results"]?.arrayValue?.count, 2)
    XCTAssertEqual(result.output["results"]?.arrayValue?.first?.objectValue?["title"], .string("alpha beta"))
    XCTAssertEqual(result.output["evidence"]?.arrayValue?.first?.objectValue?["lead_image_url"], .string("https://images.test/4.jpg"))
  }

  private func imageFusionHit(_ title: String, page: String, image: String, excerpt: String = "") -> AgentIOSPublicSearchParser.Hit {
    .init(title: title, url: "https://sources.test/" + page, excerpt: excerpt,
      image: ["url": .string("https://images.test/" + image + ".jpg")])
  }

  func testSearchEarlyCompletionRequiresSubstantialQueryRelatedExcerpts() {
    var candidates = (0..<3).map { index in
      AgentIOSWebSearchCompletionPolicy.Candidate(provider: "bing", title: "alpha",
        url: "https://site\(index).test/article", excerpt: "A sufficiently long readable search result summary.")
    }
    XCTAssertFalse(searchCanFinish(candidates, query: "alpha beta gamma"))
    for index in candidates.indices { candidates[index].title = "alpha beta" }
    XCTAssertTrue(searchCanFinish(candidates, query: "alpha beta gamma"))
    for index in candidates.indices { candidates[index].excerpt = "Short" }
    XCTAssertFalse(searchCanFinish(candidates, query: "alpha beta gamma"))
  }

  func testBalancedSearchCompletionNeedsDistinctCanonicalSourcesAndEngines() {
    var candidates = (0..<6).map { index in
      AgentIOSWebSearchCompletionPolicy.Candidate(provider: "bing", title: "alpha beta",
        url: "https://site\(index % 3).test/article/\(index)", excerpt: "A sufficiently long readable search result summary.")
    }
    XCTAssertFalse(searchCanFinish(candidates, query: "alpha beta", profile: "balanced", limit: 6))
    candidates[5].provider = "duckduckgo"
    XCTAssertTrue(searchCanFinish(candidates, query: "alpha beta", profile: "balanced", limit: 6))
    candidates[5].url = candidates[0].url + "?utm_source=duplicate"
    XCTAssertFalse(searchCanFinish(candidates, query: "alpha beta", profile: "balanced", limit: 6))
  }

  func testImageEarlyCompletionCountsDistinctImagesAndKeepsExplicitAndDeepSources() {
    var candidates = (0..<2).map { index in
      AgentIOSWebSearchCompletionPolicy.Candidate(provider: "sogou_image", title: "Picture",
        url: "https://source.test/article", excerpt: "", imageURL: "https://images.test/\(index).jpg")
    }
    XCTAssertTrue(searchCanFinish(candidates, query: "picture", limit: 2, imageOnly: true))
    XCTAssertFalse(searchCanFinish(candidates, query: "picture", limit: 2, imageOnly: true, explicit: true))
    XCTAssertFalse(searchCanFinish(candidates, query: "picture", profile: "deep", limit: 2, imageOnly: true))
    candidates[1].imageURL = candidates[0].imageURL
    XCTAssertFalse(searchCanFinish(candidates, query: "picture", limit: 2, imageOnly: true))
    candidates[1].imageURL = "https://user:secret@images.test/other.jpg"
    XCTAssertFalse(searchCanFinish(candidates, query: "picture", limit: 2, imageOnly: true))
  }

  func testImageCompletionUsesFusionIdentityWithoutRewritingOriginalURLs() {
    let image = "https://images.test/picture.jpg"
    var candidates = [image, image + "?utm_source=other#preview"].map {
      AgentIOSWebSearchCompletionPolicy.Candidate(provider: "sogou_image", title: "Picture",
        url: "https://source.test/article", excerpt: "", imageURL: $0)
    }
    XCTAssertFalse(searchCanFinish(candidates, query: "picture", limit: 2, imageOnly: true))
    let duplicates = candidates.map {
      AgentIOSPublicSearchParser.Hit(title: $0.title, url: $0.url, excerpt: $0.excerpt,
        image: ["url": .string($0.imageURL)])
    }
    XCTAssertEqual(AgentIOSWebSearchFusion.fuse(query: "picture",
      groups: [.init(sourceID: "sogou_image", results: duplicates, vertical: .image)],
      limit: 2, nowMillis: 0, includeImages: true).count, 1)
    candidates[1].imageURL = "https://www.images.test:443/picture.jpg/"
    XCTAssertFalse(searchCanFinish(candidates, query: "picture", limit: 2, imageOnly: true))
    candidates[1].imageURL = image + "?size=large"
    XCTAssertTrue(searchCanFinish(candidates, query: "picture", limit: 2, imageOnly: true))
    XCTAssertEqual(candidates[0].imageURL, image)
    XCTAssertEqual(candidates[1].imageURL, image + "?size=large")
    let hits = candidates.map {
      AgentIOSPublicSearchParser.Hit(title: $0.title, url: $0.url, excerpt: $0.excerpt,
        image: ["url": .string($0.imageURL)])
    }
    XCTAssertEqual(AgentIOSWebSearchFusion.fuse(query: "picture",
      groups: [.init(sourceID: "sogou_image", results: hits, vertical: .image)],
      limit: 2, nowMillis: 0, includeImages: true).count, 2)
  }

  func testImageCompletionRejectsCandidatesFusionCannotDisplay() {
    let valid = AgentIOSWebSearchCompletionPolicy.Candidate(provider: "sogou_image", title: "Picture",
      url: "https://source.test/article", excerpt: "", imageURL: "https://images.test/one.jpg")
    var other = valid
    other.imageURL = "https://images.test/two.jpg"
    for title in ["", " \n\t"] {
      other.title = title
      XCTAssertFalse(searchCanFinish([valid, other], query: "picture", limit: 2, imageOnly: true))
    }
    other.title = "Picture"
    for unsafe in ["file:///private/image.jpg", "https://user:secret@images.test/two.jpg", ""] {
      other.imageURL = unsafe
      XCTAssertFalse(searchCanFinish([valid, other], query: "picture", limit: 2, imageOnly: true))
    }
    other.imageURL = "https://images.test/two.jpg"
    other.url = "file:///private/article"
    XCTAssertFalse(searchCanFinish([valid, other], query: "picture", limit: 2, imageOnly: true))
    other.url = valid.url
    XCTAssertTrue(searchCanFinish([valid, other], query: "picture", limit: 2, imageOnly: true))
    XCTAssertFalse(searchCanFinish([valid, other], query: "picture", limit: 2, imageOnly: true, explicit: true))
    XCTAssertFalse(searchCanFinish([valid, other], query: "picture", profile: "deep", limit: 2, imageOnly: true))
  }

  func testSearchCompletionUsesCompatibilityNormalizedAndCJKQueryTokens() {
    for (query, title) in [("\u{ff27}\u{ff30}\u{ff34}\u{ff0d}\u{ff14}", "GPT-4"),
      ("\u{4e2d}\u{56fd}\u{822a}\u{5929}", "\u{4e2d}\u{56fd}\u{822a}\u{5929}"), ("\u{732b}", "\u{732b}")] {
      let candidates = (0..<3).map { index in
        AgentIOSWebSearchCompletionPolicy.Candidate(provider: "bing", title: title,
          url: "https://site\(index).test/article", excerpt: "A sufficiently long readable search result summary.")
      }
      XCTAssertTrue(searchCanFinish(candidates, query: query), query)
    }
  }

  private func searchCanFinish(_ candidates: [AgentIOSWebSearchCompletionPolicy.Candidate], query: String,
    profile: String = "fast", limit: Int = 3, imageOnly: Bool = false, explicit: Bool = false) -> Bool {
    AgentIOSWebSearchCompletionPolicy.hasSufficientEvidence(profile: profile, explicitSources: explicit,
      groups: [], limit: limit, providerCount: Set(candidates.map(\.provider)).count,
      query: query, candidates: candidates, imageOnly: imageOnly)
  }

  func testSogouImageParserKeepsOriginalSourceDimensionsAndThumbnailFallback() throws {
    let html = #"<script>window.__INITIAL_STATE__={"searchList":{"searchList":[{"title":"Galaxy <b>photo</b>","url":"https://source.example/page","oriPicUrl":"https://images.example/original.jpg","thumbUrl":"https://images.example/thumb.jpg","width":2048,"height":1024},{"title":"Duplicate","url":"https://source.example/another","oriPicUrl":"https://images.example/original.jpg"},{"title":"Fallback","url":"http://source.example/page","oriPicUrl":"http://images.example/not-https.jpg","thumbUrl":"https://images.example/fallback.jpg","thumbWidth":320,"thumbHeight":180},{"title":"Unsafe","url":"file:///private/data","oriPicUrl":"https://images.example/unsafe.jpg"}]}};</script>"#
    let hits = try AgentIOSPublicSearchParser.sogouImages(html, limit: 5)
    XCTAssertEqual(hits.count, 2)
    XCTAssertEqual(hits[0].title, "Galaxy photo")
    XCTAssertEqual(hits[0].image?["url"], .string("https://images.example/original.jpg"))
    XCTAssertEqual(hits[0].image?["source_url"], .string(hits[0].url))
    XCTAssertEqual(hits[0].image?["width"], .int(2048))
    XCTAssertEqual(hits[1].image?["url"], .string("https://images.example/fallback.jpg"))
    XCTAssertEqual(hits[1].image?["width"], .int(320))
    XCTAssertThrowsError(try AgentIOSPublicSearchParser.sogouImages("<script>secret()</script>", limit: 2))
  }

  func testImageSearchReachesPublicEndpointAndKeepsImagesThroughEvidenceProjection() throws {
    final class Images: AgentIOSURLSessionWebTransporting {
      var requests: [AgentIOSURLSessionWebRequest] = []
      func execute(_ request: AgentIOSURLSessionWebRequest) throws -> AgentIOSURLSessionWebResponse {
        requests.append(request)
        let html = #"<script>window.__INITIAL_STATE__={"searchList":{"searchList":[{"title":"Galaxy first","url":"https://source.example/page","oriPicUrl":"https://images.example/first.jpg","width":640,"height":480},{"title":"Galaxy second","url":"https://source.example/page","oriPicUrl":"https://images.example/second.jpg","width":640,"height":480}]}};</script>"#
        return AgentIOSURLSessionWebResponse(statusCode: 200, finalURL: request.url,
          headers: ["content-type": "text/html; charset=utf-8"], body: Data(html.utf8), retrievedAtEpochMillis: 1100)
      }
    }
    let transport = Images()
    let media = AgentIOSURLSessionWebMediaToolProvider(transport: transport, nowMillis: { 1000 })
    let provider = AgentIOSURLSessionWebIntelligenceProvider(webMediaProvider: media, nowMillis: { 1200 })
    let registry = try AgentNativeToolRegistry().registerExecutables(
      AgentPhoneNativeToolCatalog.webIntelligenceExecutableDefinitions(provider: provider))
    let context = AgentNativeToolInvocationContext(invocationId: "public-images",
      grantedPermissions: [AgentIOSWebIntelligenceNativeToolCatalog.networkPermission],
      grantedConsents: [AgentIOSWebIntelligenceNativeToolCatalog.publicWebConsent])
    let output = registry.invoke(AgentIOSWebIntelligenceNativeToolCatalog.search,
      input: ["query": .string("Galaxy"), "limit": .int(2), "verticals": .array([.string("image")]), "engines": .array([.string("sogou_image")]), "use_cache": .bool(true)],
      context: context, hooks: AgentNativeToolInvocationHooks(nowMillis: { 1000 }))
    XCTAssertTrue(output.isSuccess, output.error?.message ?? "")
    XCTAssertEqual(transport.requests.count, 1)
    XCTAssertEqual(transport.requests.first?.url.host, "pic.sogou.com")
    XCTAssertEqual(output.output["results"]?.arrayValue?.count, 2)
    XCTAssertEqual(output.output["results"]?.arrayValue?.first?.objectValue?["images"]?.arrayValue?.first?.objectValue?["width"], .int(640))
    XCTAssertEqual(output.output["evidence"]?.arrayValue?.last?.objectValue?["lead_image_url"], .string("https://images.example/second.jpg"))
    XCTAssertEqual(output.output["cache"]?.objectValue?["hit"], .bool(false))
    let unsupported = registry.invoke(AgentIOSWebIntelligenceNativeToolCatalog.search,
      input: ["query": .string("Galaxy"), "engines": .array([.string("unknown_image")])],
      context: context, hooks: AgentNativeToolInvocationHooks(nowMillis: { 1000 }))
    XCTAssertEqual(unsupported.error?.code, "unsupported_image_engine")
    XCTAssertEqual(transport.requests.count, 1)
  }

  func testPublicSearchParserKeepsCardsAndSnippetsButNotNavigationOrAds() throws {
    let html = """
    <nav><h2><a href='https://nav.example/'>Navigation</a></h2></nav>
    <div class='ads'><h2><a href='https://ads.example/'>Ad</a></h2></div>
    <li class='b_algo'><h2><a href='https://evidence.example/a#first'>Real <b>evidence</b></a></h2>
    <div class='b_caption'><p>Readable result summary.</p></div></li>
    <li class='b_algo'><h2><a href='https://evidence.example/a#again'>Duplicate</a></h2></li>
    <script>"<h2><a href='https://script.example/'>Not evidence</a></h2>"</script>
    """
    let hits = try AgentIOSPublicSearchParser.parse(html, baseURL: "https://www.bing.com/search?q=test", limit: 8)
    XCTAssertEqual(hits, [.init(title: "Real evidence", url: "https://evidence.example/a", excerpt: "Readable result summary.")])
    XCTAssertTrue(try AgentIOSPublicSearchParser.parse(html, baseURL: "https://www.bing.com", limit: 0).isEmpty)
  }

  func testPublicSearchParserUnwrapsOwnedRedirectsAndRejectsUnsafeDestinations() throws {
    let target = "https://evidence.example/article?x=1&y=2"
    let encoded = Data(target.utf8).base64EncodedString().replacingOccurrences(of: "+", with: "-")
      .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    XCTAssertEqual(AgentIOSPublicSearchParser.destination("/ck/a?u=a1" + encoded, baseURL: "https://cn.bing.com/search"), target)
    XCTAssertEqual(AgentIOSPublicSearchParser.destination("//duckduckgo.com/l/?uddg=https%3A%2F%2Fevidence.example%2Farticle",
      baseURL: "https://html.duckduckgo.com/html/"), "https://evidence.example/article")
    XCTAssertEqual(AgentIOSPublicSearchParser.destination("https://other.example/?url=https%3A%2F%2Fevidence.example",
      baseURL: "https://www.bing.com"), "https://other.example/?url=https%3A%2F%2Fevidence.example")
    for raw in ["javascript:alert(1)", "file:///private/data", "https://user:pass@evidence.example/", "/ck/a?u=a1!"] {
      XCTAssertNil(AgentIOSPublicSearchParser.destination(raw, baseURL: "https://www.bing.com/search"), raw)
    }
  }

  func testPublicSearchParserUsesBaiduCardDestinationAndReportsVerification() throws {
    let html = """
    <div class='c-container' mu='https://evidence.example/article'><h3>
    <a href='https://www.baidu.com/link?url=opaque'>Evidence title</a></h3>
    <div class='c-abstract'>Evidence summary</div></div>
    """
    XCTAssertEqual(try AgentIOSPublicSearchParser.parse(html, baseURL: "https://www.baidu.com/s?wd=test", limit: 3),
      [.init(title: "Evidence title", url: "https://evidence.example/article", excerpt: "Evidence summary")])
    for page in ["https://wappass.baidu.com/static/captcha/test", "https://www.baidu.com/s?wd=test"] {
      XCTAssertThrowsError(try AgentIOSPublicSearchParser.parse(
        "<title>\u{767e}\u{5ea6}\u{5b89}\u{5168}\u{9a8c}\u{8bc1}</title>", baseURL: page, limit: 3)) { error in
        guard case AgentIOSURLSessionWebError.sourceVerificationRequired = error else {
          return XCTFail("Expected a non-retryable source verification diagnostic")
        }
      }
    }
  }

  func testWebTextDecoderHonorsTransportMetaAndByteOrderMark() {
    let chineseBytes: [UInt8] = [0xD6, 0xD0, 0xCE, 0xC4]
    let expected = "\u{4E2D}\u{6587}"
    let html = Data(Array("<html><head><meta http-equiv='Content-Type' content='text/html; charset=gb18030'></head><p>".utf8)
      + chineseBytes + Array("</p></html>".utf8))
    let meta = AgentIOSWebTextDecoder.decode(html, contentType: "text/html")
    XCTAssertTrue(meta.lossless)
    XCTAssertTrue(meta.text.contains(expected))
    XCTAssertEqual(meta.charset, "GB18030")

    let cp1252 = AgentIOSWebTextDecoder.decode(Data([0x80]), contentType: "text/plain; charset=\"windows-1252\"")
    XCTAssertTrue(cp1252.lossless)
    XCTAssertEqual(cp1252.text, "\u{20AC}")

    let bom = AgentIOSWebTextDecoder.decode(Data([0xFF, 0xFE, 0x41, 0x00]),
      contentType: "text/html; charset=windows-1252")
    XCTAssertTrue(bom.lossless)
    XCTAssertEqual(bom.text, "A")
    XCTAssertEqual(bom.charset, "UTF-16LE")
  }

  func testWebTextDecoderDoesNotReuseLossyCacheEntries() {
    let damaged = AgentIOSWebTextDecoder.decode(Data([0xFF]), contentType: "text/plain")
    XCTAssertFalse(damaged.lossless)
    XCTAssertFalse(AgentIOSWebTextDecoder.reusable(content: damaged.text, metadata: [:]))
    XCTAssertFalse(AgentIOSWebTextDecoder.reusable(content: "Some text", metadata: ["text_decoding_lossless": "false"]))
    XCTAssertTrue(AgentIOSWebTextDecoder.reusable(content: "Clean legacy page", metadata: [:]))
  }

  func testModelSelectedRoutingUsesExplicitOfficialDocumentationSource() {
    let selection = AgentIOSWebIntelligenceQueryRouting.select(
      query: "Android app process lifecycle and WorkManager official documentation",
      requestedVerticals: [.docs],
      requestedEngineIds: ["android_developers"]
    )

    XCTAssertEqual(selection.inferredVerticals, [])
    XCTAssertEqual(selection.selected.first?.id, "android_developers")
    XCTAssertEqual(selection.strategy, "model_selected_topics")
  }

  func testUnscopedRoutingDoesNotGuessSourcesFromQueryText() {
    let selection = AgentIOSWebIntelligenceQueryRouting.select(
      query: "Android official documentation",
      requestedVerticals: [],
      requestedEngineIds: []
    )

    XCTAssertTrue(selection.inferredVerticals.isEmpty)
    XCTAssertTrue(selection.selected.isEmpty)
    XCTAssertEqual(selection.strategy, "broad_unscoped")
  }

  func testAgentIOSWebMediaNativeToolCatalogAndExecutorMirrorsAndroidDefaultTools() throws {
    final class FakeWebMediaProvider: AgentIOSWebMediaToolProviding {
      var implementationId = "fake.ios.web_media"
      var declaredNetworkPolicy: String?
      var currentAvailability: AgentNativeToolAvailability = .available
      var invokedOperations: [AgentIOSWebMediaOperation] = []
      var capturedInputs: [AgentMcpJSONObject] = []

      func availability(operation: AgentIOSWebMediaOperation) -> AgentNativeToolAvailability {
        currentAvailability
      }

      func invoke(
        operation: AgentIOSWebMediaOperation,
        input: AgentMcpJSONObject,
        invocation: AgentNativeToolInvocation
      ) -> AgentNativeToolExecutionResult {
        invokedOperations.append(operation)
        capturedInputs.append(input)
        let sha = String(repeating: "a", count: 64)
        switch operation {
        case .webSearch:
          var metadata: AgentMcpJSONObject = [:]
          if let declaredNetworkPolicy { metadata["network_policy"] = .string(declaredNetworkPolicy) }
          return AgentNativeToolExecutionResult.success(
            output: commonWeb(method: "get").merging([
              "query": input["query"] ?? .string("GalaxySSI"),
              "results": .array([.object(["title": .string("GalaxySSI"), "url": .string("https://galaxyssi.example")])]),
              "result_count": .int(1)
            ]) { current, _ in current }, metadata: metadata
          )
        case .webOpen, .browserRender:
          return AgentNativeToolExecutionResult.success(
            output: commonWeb(method: "get").merging([
              "text": .string("GalaxySSI page"),
              "html_sha256": .string(sha),
              "render_mode": .string(operation == .browserRender ? "isolated_static_dom" : "bounded_http")
            ]) { current, _ in current }
          )
        case .browserSessionCreate, .browserSessionNavigate, .browserSessionBack:
          return AgentNativeToolExecutionResult.success(
            output: commonWeb(method: "get").merging([
              "browser_id": .string("browser-session-0001"),
              "current_url": .string("https://galaxyssi.example"),
              "history_count": .int(operation == .browserSessionNavigate ? 2 : 1),
              "expires_at_epoch_ms": .int(5_000),
              "text": .string("session page"),
              "html_sha256": .string(sha)
            ]) { current, _ in current }
          )
        case .browserSessionOperationStatus:
          return .success(output: [
            "request_id": input["request_id"] ?? .string("request"),
            "operation": .string("navigate"), "state": .string("completed"), "observed_at_epoch_ms": .int(5_000),
            "business_success_verified": .bool(false), "outcome_unknown": .bool(false),
            "verification_required": .bool(true), "missing_receipt_means_not_executed": .bool(false)
          ])
        case .browserSessionClose:
          return AgentNativeToolExecutionResult.success(
            output: [
              "browser_id": input["browser_id"] ?? .string("browser-session-0001"),
              "closed": .bool(true),
              "expires_at_epoch_ms": .int(0)
            ]
          )
        case .httpRequest:
          return AgentNativeToolExecutionResult.success(
            output: commonWeb(method: input["method"]?.stringValue?.lowercased() == "head" ? "head" : "get")
              .merging(["text": .string("ok")]) { current, _ in current }
          )
        case .fileDownload, .webDownload:
          return AgentNativeToolExecutionResult.success(
            output: commonWeb(method: "get").merging([
              "destination_content_uri": input["destination_content_uri"] ?? .string("content://downloads/item"),
              "size_bytes": .int(128),
              "sha256": .string(sha)
            ]) { current, _ in current },
            metadata: ["writer_implementation": .string("fake.content.writer")]
          )
        case .webHead:
          return AgentNativeToolExecutionResult.success(output: commonWeb(method: "head"))
        case .webFetch:
          return AgentNativeToolExecutionResult.success(
            output: commonWeb(method: "get").merging([
              "text": .string("hello"),
              "charset": .string("UTF-8"),
              "size_bytes": .int(5),
              "sha256": .string(sha)
            ]) { current, _ in current }
          )
        case .ocrRecognizeContent:
          return AgentNativeToolExecutionResult.success(
            output: [
              "text": .string("invoice total"),
              "lines": .array([
                .object([
                  "text": .string("invoice total"),
                  "left": .int(0),
                  "top": .int(0),
                  "right": .int(200),
                  "bottom": .int(40),
                  "language_tag": .string("en"),
                  "block_index": .int(0),
                  "line_index": .int(0)
                ])
              ]),
              "blocks": .array([
                .object([
                  "text": .string("invoice total"),
                  "left": .int(0),
                  "top": .int(0),
                  "right": .int(200),
                  "bottom": .int(40),
                  "line_count": .int(1)
                ])
              ]),
              "content_uri": input["content_uri"] ?? .string("content://captures/1"),
              "source_kind": input["source_kind"] ?? .string("image"),
              "script_hint": input["script_hint"] ?? .string("auto"),
              "observed_at_epoch_ms": .int(1_000)
            ]
          )
        case .contentExtract:
          return AgentNativeToolExecutionResult.failure(code: "unexpected_provider_call", message: "content.extract should run locally")
        }
      }

      private func commonWeb(method: String) -> AgentMcpJSONObject {
        [
          "method": .string(method),
          "status_code": .int(200),
          "content_type": .string("text/html; charset=utf-8"),
          "content_length_bytes": .int(128),
          "requested_at_epoch_ms": .int(1_000),
          "retrieved_at_epoch_ms": .int(1_100),
          "response_headers": .object(["content-type": .string("text/html; charset=utf-8")]),
          "source": .object([
            "requested_url": .string("https://galaxyssi.example"),
            "final_url": .string("https://galaxyssi.example"),
            "redirect_chain": .array([]),
            "dns_resolution": .array([
              .object([
                "host": .string("galaxyssi.example"),
                "addresses": .array([.string("203.0.113.10")])
              ])
            ])
          ])
        ]
      }
    }

    let provider = FakeWebMediaProvider()
    let definitions = AgentIOSWebMediaNativeToolCatalog.definitions(provider: provider)
    let registry = try AgentNativeToolRegistry().registerExecutables(
      AgentPhoneNativeToolCatalog.webMediaExecutableDefinitions(provider: provider)
    )
    let networkContext = AgentNativeToolInvocationContext(
      grantedPermissions: [AgentIOSWebMediaNativeToolCatalog.publicHttpsNetworkPermission],
      grantedConsents: [AgentIOSWebMediaNativeToolCatalog.publicWebConsent]
    )
    let sessionContext = AgentNativeToolInvocationContext(
      grantedPermissions: [
        AgentIOSWebMediaNativeToolCatalog.publicHttpsNetworkPermission,
        AgentIOSWebMediaNativeToolCatalog.browserSessionPermission
      ],
      grantedConsents: [
        AgentIOSWebMediaNativeToolCatalog.publicWebConsent,
        AgentIOSWebMediaNativeToolCatalog.browserSessionConsent
      ]
    )
    let downloadContext = AgentNativeToolInvocationContext(
      idempotencyKey: "download-1",
      grantedPermissions: [
        AgentIOSWebMediaNativeToolCatalog.publicHttpsNetworkPermission,
        AgentIOSWebMediaNativeToolCatalog.contentUriPermission
      ],
      grantedConsents: [
        AgentIOSWebMediaNativeToolCatalog.publicWebConsent,
        AgentIOSWebMediaNativeToolCatalog.webDownloadConsent,
        AgentIOSWebMediaNativeToolCatalog.contentUriWriteConsent
      ]
    )
    let ocrContext = AgentNativeToolInvocationContext(
      grantedPermissions: [AgentIOSWebMediaNativeToolCatalog.contentUriPermission],
      grantedConsents: [AgentIOSWebMediaNativeToolCatalog.contentUriReadConsent]
    )
    let extractContext = AgentNativeToolInvocationContext(
      grantedConsents: [AgentIOSWebMediaNativeToolCatalog.localContentExtractConsent]
    )

    XCTAssertEqual(Set(definitions.map(\.id)), AgentIOSWebMediaNativeToolCatalog.toolIds)
    XCTAssertEqual(registry.ids(), AgentIOSWebMediaNativeToolCatalog.toolIds)
    XCTAssertTrue(AgentIOSWebMediaNativeToolCatalog.toolIds.isDisjoint(with: AgentIOSMediaNativeToolCatalog.toolIds))
    XCTAssertTrue(AgentPhoneNativeToolCatalog.defaultToolIds.contains(AgentIOSWebMediaNativeToolCatalog.webSearch))
    XCTAssertTrue(AgentPhoneNativeToolCatalog.defaultToolIds.contains(AgentIOSWebMediaNativeToolCatalog.webFetch))
    XCTAssertTrue(AgentPhoneNativeToolCatalog.defaultToolIds.contains(AgentIOSWebMediaNativeToolCatalog.ocrRecognizeContent))
    definitions.forEach { definition in
      XCTAssertEqual(definition.executorId, AgentIOSWebMediaNativeToolCatalog.executorId)
      XCTAssertEqual(definition.descriptor.location, .application)
      XCTAssertFalse(definition.descriptor.capabilities.isEmpty)
      XCTAssertFalse(definition.descriptor.requiredPermissions.isEmpty)
      XCTAssertFalse(definition.descriptor.requiredConsents.isEmpty)
      XCTAssertEqual(definition.provenanceMetadata["platform"], "ios_phone")
      XCTAssertEqual(definition.provenanceMetadata["result_policy"], "bounded-v1")
    }

    let webDownload = try XCTUnwrap(definitions.first { $0.id == AgentIOSWebMediaNativeToolCatalog.webDownload })
    XCTAssertEqual(webDownload.descriptor.risk, .medium)
    XCTAssertEqual(webDownload.descriptor.idempotency, .idempotencyKeyRequired)
    XCTAssertTrue(webDownload.descriptor.requiredConsents.contains { $0.id == AgentIOSWebMediaNativeToolCatalog.webDownloadConsent })
    XCTAssertEqual(webDownload.provenanceMetadata["destination_scope"], "user_authorized_content_uri")

    let extracted = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.contentExtract,
      input: ["content": .string("<p>Hello&nbsp;ASI</p><script>secret()</script>")],
      context: extractContext
    )
    let search = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.webSearch,
      input: ["query": .string("GalaxySSI"), "max_results": .int(1)],
      context: networkContext
    )
    let session = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.browserSessionCreate,
      input: ["url": .string("https://galaxyssi.example")],
      context: sessionContext
    )
    let invalidURL = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.webFetch,
      input: ["url": .string("http://galaxyssi.example")],
      context: networkContext
    )
    let missingDownloadKey = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.webDownload,
      input: [
        "url": .string("https://galaxyssi.example/file.txt"),
        "destination_content_uri": .string("content://downloads/file.txt")
      ],
      context: AgentNativeToolInvocationContext(
        grantedPermissions: [
          AgentIOSWebMediaNativeToolCatalog.publicHttpsNetworkPermission,
          AgentIOSWebMediaNativeToolCatalog.contentUriPermission
        ],
        grantedConsents: [
          AgentIOSWebMediaNativeToolCatalog.publicWebConsent,
          AgentIOSWebMediaNativeToolCatalog.webDownloadConsent,
          AgentIOSWebMediaNativeToolCatalog.contentUriWriteConsent
        ]
      )
    )
    let download = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.fileDownload,
      input: [
        "url": .string("https://galaxyssi.example/file.txt"),
        "destination_content_uri": .string("content://downloads/file.txt")
      ],
      context: downloadContext
    )
    let ocr = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.ocrRecognizeContent,
      input: [
        "content_uri": .string("file://selected/capture.png"),
        "source_kind": .string("image")
      ],
      context: ocrContext
    )
    let unavailableProvider = FakeWebMediaProvider()
    unavailableProvider.currentAvailability = AgentNativeToolAvailability(
      status: .requiresSetup,
      reason: "Web provider missing"
    )
    let unavailableRegistry = try AgentNativeToolRegistry().registerExecutables(
      AgentPhoneNativeToolCatalog.webMediaExecutableDefinitions(provider: unavailableProvider)
    )
    let unavailable = unavailableRegistry.invoke(
      AgentIOSWebMediaNativeToolCatalog.webFetch,
      input: ["url": .string("https://galaxyssi.example")],
      context: networkContext
    )

    XCTAssertTrue(extracted.isSuccess)
    XCTAssertEqual(extracted.output["text"], .string("Hello ASI"))
    XCTAssertEqual(extracted.metadata["script_execution"], .bool(false))
    XCTAssertFalse(provider.invokedOperations.contains(.contentExtract))
    XCTAssertTrue(search.isSuccess)
    XCTAssertEqual(search.output["operation"], .string("web.search"))
    XCTAssertEqual(search.metadata["network_policy"], .string("provider_network_policy_unspecified"))
    XCTAssertTrue(session.isSuccess)
    XCTAssertEqual(session.output["browser_id"], .string("browser-session-0001"))
    XCTAssertEqual(invalidURL.status, .failed)
    XCTAssertEqual(invalidURL.error?.code, "invalid_url")
    XCTAssertEqual(missingDownloadKey.status, .rejected)
    XCTAssertEqual(missingDownloadKey.error?.code, "missing_idempotency_key")
    XCTAssertTrue(download.isSuccess)
    XCTAssertEqual(download.metadata["auto_execute"], .bool(false))
    XCTAssertTrue(ocr.isSuccess)
    XCTAssertEqual(ocr.output["script_hint"], .string("auto"))
    XCTAssertEqual(provider.invokedOperations, [.webSearch, .browserSessionCreate, .fileDownload, .ocrRecognizeContent])
    XCTAssertEqual(provider.capturedInputs.last?["script_hint"], .string("auto"))
    XCTAssertEqual(unavailable.status, .unavailable)
    XCTAssertEqual(unavailable.error?.code, "tool_unavailable")
    XCTAssertTrue(unavailableProvider.invokedOperations.isEmpty)
    for definition in definitions where [AgentIOSWebMediaNativeToolCatalog.webSearch,
      AgentIOSWebMediaNativeToolCatalog.webFetch, AgentIOSWebMediaNativeToolCatalog.httpRequest,
      AgentIOSWebMediaNativeToolCatalog.webHead, AgentIOSWebMediaNativeToolCatalog.fileDownload,
      AgentIOSWebMediaNativeToolCatalog.webDownload].contains(definition.id) {
      XCTAssertEqual(definition.provenanceMetadata["network_policy"], "provider_network_policy_unspecified")
    }
    provider.declaredNetworkPolicy = "synthetic_explicit_policy"
    var declaredContext = networkContext
    declaredContext.invocationId = "declared-network-policy"
    let declared = registry.invoke(AgentIOSWebMediaNativeToolCatalog.webSearch,
      input: ["query": .string("GalaxySSI"), "max_results": .int(1)], context: declaredContext)
    XCTAssertTrue(declared.isSuccess)
    XCTAssertEqual(declared.metadata["network_policy"], .string("synthetic_explicit_policy"))
  }

  func testAgentIOSURLSessionWebMediaProviderExecutesBoundedHTTPSTools() throws {
    final class FakeURLSessionWebTransport: AgentIOSURLSessionWebTransporting {
      var requests: [AgentIOSURLSessionWebRequest] = []
      var responses: [AgentIOSURLSessionWebResponse]

      init(responses: [AgentIOSURLSessionWebResponse]) {
        self.responses = responses
      }

      func execute(_ request: AgentIOSURLSessionWebRequest) throws -> AgentIOSURLSessionWebResponse {
        requests.append(request)
        guard !responses.isEmpty else {
          throw AgentIOSURLSessionWebError.transportFailed("missing fake response")
        }
        return responses.removeFirst()
      }
    }

    func response(
      statusCode: Int,
      url: String,
      headers: [String: String],
      body: Data = Data()
    ) -> AgentIOSURLSessionWebResponse {
      AgentIOSURLSessionWebResponse(
        statusCode: statusCode,
        finalURL: URL(string: url)!,
        headers: headers,
        body: body,
        retrievedAtEpochMillis: 1_100
      )
    }

    let textBody = Data("hello".utf8)
    let jsonBody = Data("{\"ok\":true}".utf8)
    let htmlBody = Data("<html><body><h1>Hello&nbsp;ASI</h1><script>secret()</script><p>Done</p></body></html>".utf8)
    let searchBody = Data("""
      <html><body>
      <li class='b_algo'><h2><a href='https://docs.galaxyssi.example'>GalaxySSI Docs</a></h2></li>
      <a class='result__a' href='/l/?uddg=https%3A%2F%2Fblog.galaxyssi.example'>GalaxySSI Blog</a>
      </body></html>
      """.utf8)
    let transport = FakeURLSessionWebTransport(responses: [
      response(
        statusCode: 200,
        url: "https://cn.bing.com/search?q=GalaxySSI&count=2",
        headers: ["content-type": "text/html; charset=utf-8"],
        body: searchBody
      ),
      response(
        statusCode: 302,
        url: "https://galaxyssi.example/start",
        headers: ["location": "/final"]
      ),
      response(
        statusCode: 200,
        url: "https://galaxyssi.example/final",
        headers: [
          "content-type": "text/plain; charset=utf-8",
          "content-length": "5",
          "etag": "abc"
        ],
        body: textBody
      ),
      response(
        statusCode: 200,
        url: "https://galaxyssi.example/info",
        headers: [
          "content-type": "text/html; charset=utf-8",
          "content-length": "12"
        ]
      ),
      response(
        statusCode: 200,
        url: "https://galaxyssi.example/api",
        headers: [
          "content-type": "application/json; charset=utf-8",
          "content-length": "11"
        ],
        body: jsonBody
      ),
      response(
        statusCode: 200,
        url: "https://galaxyssi.example/page",
        headers: ["content-type": "text/html; charset=utf-8"],
        body: htmlBody
      )
    ])
    let provider = AgentIOSURLSessionWebMediaToolProvider(transport: transport, nowMillis: { 1_000 })
    let definitions = AgentIOSWebMediaNativeToolCatalog.definitions()
    let defaultFetch = try XCTUnwrap(definitions.first { $0.id == AgentIOSWebMediaNativeToolCatalog.webFetch })
    let defaultSearch = try XCTUnwrap(definitions.first { $0.id == AgentIOSWebMediaNativeToolCatalog.webSearch })
    XCTAssertEqual(defaultFetch.descriptor.availability.status, .available)
    XCTAssertEqual(defaultFetch.provenanceMetadata["network_policy"], "public_https_urlsession_revalidated_v1")
    XCTAssertEqual(defaultFetch.provenanceMetadata["redirect_policy"], "manual_revalidate_each_hop")
    XCTAssertEqual(defaultSearch.descriptor.availability.status, .available)

    let registry = try AgentNativeToolRegistry().registerExecutables(
      AgentPhoneNativeToolCatalog.webMediaExecutableDefinitions(provider: provider)
    )
    let context = AgentNativeToolInvocationContext(
      grantedPermissions: [AgentIOSWebMediaNativeToolCatalog.publicHttpsNetworkPermission],
      grantedConsents: [AgentIOSWebMediaNativeToolCatalog.publicWebConsent]
    )
    let hooks = AgentNativeToolInvocationHooks(nowMillis: { 1_000 })

    let search = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.webSearch,
      input: ["query": .string("GalaxySSI"), "max_results": .int(2)],
      context: context,
      hooks: hooks
    )
    let fetched = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.webFetch,
      input: ["url": .string("https://galaxyssi.example/start"), "max_bytes": .int(1_024)],
      context: context,
      hooks: hooks
    )
    let head = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.webHead,
      input: ["url": .string("https://galaxyssi.example/info")],
      context: context,
      hooks: hooks
    )
    let httpGet = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.httpRequest,
      input: [
        "url": .string("https://galaxyssi.example/api"),
        "method": .string("GET")
      ],
      context: context,
      hooks: hooks
    )
    let opened = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.webOpen,
      input: ["url": .string("https://galaxyssi.example/page")],
      context: context,
      hooks: hooks
    )

    XCTAssertTrue(search.isSuccess)
    XCTAssertEqual(search.output["query"], .string("GalaxySSI"))
    XCTAssertEqual(search.output["result_count"], .int(2))
    XCTAssertEqual(search.metadata["provider"], .string("bing"))
    XCTAssertEqual(search.metadata["fallback_count"], .int(0))
    let searchResults = try XCTUnwrap(search.output["results"]?.arrayValue)
    XCTAssertEqual(searchResults.first?.objectValue?["url"], .string("https://docs.galaxyssi.example"))
    XCTAssertEqual(searchResults.last?.objectValue?["url"], .string("https://blog.galaxyssi.example"))

    XCTAssertTrue(fetched.isSuccess)
    XCTAssertEqual(fetched.output["method"], .string("get"))
    XCTAssertEqual(fetched.output["status_code"], .int(200))
    XCTAssertEqual(fetched.output["content_type"], .string("text/plain"))
    XCTAssertEqual(fetched.output["text"], .string("hello"))
    XCTAssertEqual(fetched.output["charset"], .string("UTF-8"))
    XCTAssertEqual(fetched.output["size_bytes"], .int(5))
    XCTAssertEqual(fetched.output["sha256"], .string(GalaxySSIAttachmentPayloadBuilder.sha256(textBody)))
    XCTAssertEqual(fetched.metadata["network_policy"], .string("public_https_urlsession_revalidated_v1"))
    let source = try XCTUnwrap(fetched.output["source"]?.objectValue)
    let redirects = try XCTUnwrap(source["redirect_chain"]?.arrayValue)
    XCTAssertEqual(redirects.count, 1)
    XCTAssertEqual(redirects.first?.objectValue?["to_url"], .string("https://galaxyssi.example/final"))
    XCTAssertEqual(source["dns_resolution"], .array([]))

    XCTAssertTrue(head.isSuccess)
    XCTAssertEqual(head.output["method"], .string("head"))
    XCTAssertNil(head.output["text"])

    XCTAssertTrue(httpGet.isSuccess)
    XCTAssertEqual(httpGet.output["text"], .string("{\"ok\":true}"))
    XCTAssertEqual(httpGet.metadata["method"], .string("GET"))

    XCTAssertTrue(opened.isSuccess)
    let openedText = try XCTUnwrap(opened.output["text"]?.stringValue)
    XCTAssertTrue(openedText.contains("Hello ASI"))
    XCTAssertFalse(openedText.contains("secret"))
    XCTAssertEqual(opened.output["render_mode"], .string("bounded_http"))
    XCTAssertEqual(opened.metadata["javascript"], .bool(false))
    XCTAssertEqual(
      transport.requests.map(\.method),
      [.get, .get, .get, .head, .get, .get]
    )
    XCTAssertTrue(transport.requests[0].url.absoluteString.hasPrefix("https://cn.bing.com/search?"))
    XCTAssertEqual(transport.requests[2].url.absoluteString, "https://galaxyssi.example/final")
  }

  func testAgentIOSURLSessionWebMediaProviderRejectsNonTextResponses() throws {
    final class FakeURLSessionWebTransport: AgentIOSURLSessionWebTransporting {
      func execute(_ request: AgentIOSURLSessionWebRequest) throws -> AgentIOSURLSessionWebResponse {
        AgentIOSURLSessionWebResponse(
          statusCode: 200,
          finalURL: request.url,
          headers: ["content-type": "image/png", "content-length": "4"],
          body: Data([0, 1, 2, 3]),
          retrievedAtEpochMillis: 1_100
        )
      }
    }

    let provider = AgentIOSURLSessionWebMediaToolProvider(
      transport: FakeURLSessionWebTransport(),
      nowMillis: { 1_000 }
    )
    let registry = try AgentNativeToolRegistry().registerExecutables(
      AgentPhoneNativeToolCatalog.webMediaExecutableDefinitions(provider: provider)
    )
    let result = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.webFetch,
      input: ["url": .string("https://galaxyssi.example/image.png")],
      context: AgentNativeToolInvocationContext(
        grantedPermissions: [AgentIOSWebMediaNativeToolCatalog.publicHttpsNetworkPermission],
        grantedConsents: [AgentIOSWebMediaNativeToolCatalog.publicWebConsent]
      ),
      hooks: AgentNativeToolInvocationHooks(nowMillis: { 1_000 })
    )

    XCTAssertEqual(result.status, .failed)
    XCTAssertEqual(result.error?.code, "unsupported_content_type")
    XCTAssertEqual(result.error?.details["content_type"], .string("image/png"))
  }

  func testAgentIOSURLSessionWebMediaProviderDownloadsToFileURLDestination() throws {
    final class FakeURLSessionWebTransport: AgentIOSURLSessionWebTransporting {
      var requests: [AgentIOSURLSessionWebRequest] = []
      let body: Data

      init(body: Data) {
        self.body = body
      }

      func execute(_ request: AgentIOSURLSessionWebRequest) throws -> AgentIOSURLSessionWebResponse {
        requests.append(request)
        return AgentIOSURLSessionWebResponse(
          statusCode: 200,
          finalURL: request.url,
          headers: [
            "content-type": "application/pdf",
            "content-length": String(body.count)
          ],
          body: body,
          retrievedAtEpochMillis: 1_100
        )
      }
    }

    let body = Data("%PDF-1.7 GalaxySSI".utf8)
    let transport = FakeURLSessionWebTransport(body: body)
    let provider = AgentIOSURLSessionWebMediaToolProvider(transport: transport, nowMillis: { 1_000 })
    let definitions = AgentIOSWebMediaNativeToolCatalog.definitions(provider: provider)
    let downloadDefinition = try XCTUnwrap(definitions.first { $0.id == AgentIOSWebMediaNativeToolCatalog.webDownload })
    XCTAssertEqual(downloadDefinition.descriptor.availability.status, .available)
    XCTAssertEqual(downloadDefinition.provenanceMetadata["destination_scope"], "file_url_user_authorized")
    XCTAssertEqual(downloadDefinition.provenanceMetadata["writer_implementation"], "galaxyssi.ios.file_url_download_writer")

    let directory = URL(fileURLWithPath: NSTemporaryDirectory(), isDirectory: true)
    let destination = directory.appendingPathComponent("galaxyssi-web-download-\(UUID().uuidString).pdf")
    defer { try? FileManager.default.removeItem(at: destination) }
    let context = AgentNativeToolInvocationContext(
      idempotencyKey: "download-1",
      grantedPermissions: [
        AgentIOSWebMediaNativeToolCatalog.publicHttpsNetworkPermission,
        AgentIOSWebMediaNativeToolCatalog.contentUriPermission
      ],
      grantedConsents: [
        AgentIOSWebMediaNativeToolCatalog.publicWebConsent,
        AgentIOSWebMediaNativeToolCatalog.webDownloadConsent,
        AgentIOSWebMediaNativeToolCatalog.contentUriWriteConsent
      ]
    )
    let registry = try AgentNativeToolRegistry().registerExecutables(
      AgentPhoneNativeToolCatalog.webMediaExecutableDefinitions(provider: provider)
    )

    let result = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.webDownload,
      input: [
        "url": .string("https://galaxyssi.example/file.pdf"),
        "destination_content_uri": .string(destination.absoluteString)
      ],
      context: context,
      hooks: AgentNativeToolInvocationHooks(nowMillis: { 1_000 })
    )
    let unsupported = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.fileDownload,
      input: [
        "url": .string("https://galaxyssi.example/file.pdf"),
        "destination_content_uri": .string("content://downloads/file.pdf")
      ],
      context: AgentNativeToolInvocationContext(
        idempotencyKey: "download-2",
        grantedPermissions: [
          AgentIOSWebMediaNativeToolCatalog.publicHttpsNetworkPermission,
          AgentIOSWebMediaNativeToolCatalog.contentUriPermission
        ],
        grantedConsents: [
          AgentIOSWebMediaNativeToolCatalog.publicWebConsent,
          AgentIOSWebMediaNativeToolCatalog.webDownloadConsent,
          AgentIOSWebMediaNativeToolCatalog.contentUriWriteConsent
        ]
      ),
      hooks: AgentNativeToolInvocationHooks(nowMillis: { 1_000 })
    )

    XCTAssertTrue(result.isSuccess)
    XCTAssertEqual(result.output["destination_content_uri"], .string(destination.absoluteString))
    XCTAssertEqual(result.output["size_bytes"], .int(Int64(body.count)))
    XCTAssertEqual(result.output["sha256"], .string(GalaxySSIAttachmentPayloadBuilder.sha256(body)))
    XCTAssertEqual(result.metadata["writer_implementation"], .string("galaxyssi.ios.file_url_download_writer"))
    XCTAssertEqual(result.metadata["auto_execute"], .bool(false))
    let writtenBody = try XCTUnwrap(FileManager.default.contents(atPath: destination.path))
    XCTAssertEqual(writtenBody, body)
    XCTAssertEqual(unsupported.status, .failed)
    XCTAssertEqual(unsupported.error?.code, "unsupported_destination_content_uri")
    XCTAssertEqual(transport.requests.count, 1)
  }

  func testAgentIOSURLSessionWebMediaProviderRecognizesOCRContent() throws {
    final class FakeContentReader: AgentIOSWebMediaContentReading {
      var implementationId = "fake.file_reader"
      var capturedContentURI = ""
      var capturedMaxBytes: Int64 = 0

      func read(contentURI: String, maxBytes: Int64) throws -> AgentIOSWebMediaContent {
        capturedContentURI = contentURI
        capturedMaxBytes = maxBytes
        return AgentIOSWebMediaContent(
          contentURI: contentURI,
          contentType: "image/png",
          displayName: "capture.png",
          data: Data("fake-image".utf8)
        )
      }
    }

    final class FakeOCRRecognizer: AgentIOSWebMediaOCRRecognizing {
      var implementationId = "fake.vision_ocr"
      var availability: AgentNativeToolAvailability = .available
      var capturedRequest: AgentIOSWebMediaOCRRequest?
      var capturedContentType = ""

      func recognize(
        content: AgentIOSWebMediaContent,
        request: AgentIOSWebMediaOCRRequest
      ) throws -> AgentIOSWebMediaOCRResult {
        capturedContentType = content.contentType
        capturedRequest = request
        return AgentIOSWebMediaOCRResult(
          text: "Invoice Total",
          lines: [
            AgentIOSWebMediaOCRLine(
              text: "Invoice Total",
              left: 10,
              top: 20,
              right: 210,
              bottom: 58,
              languageTag: "en",
              blockIndex: 0,
              lineIndex: 0
            )
          ],
          blocks: [
            AgentIOSWebMediaOCRBlock(
              text: "Invoice Total",
              left: 10,
              top: 20,
              right: 210,
              bottom: 58,
              lineCount: 1
            )
          ],
          width: 640,
          height: 480,
          languageTags: ["en"],
          layoutMode: "vision_text_observations",
          qualityScore: 0.92,
          warnings: []
        )
      }
    }

    let reader = FakeContentReader()
    let recognizer = FakeOCRRecognizer()
    let provider = AgentIOSURLSessionWebMediaToolProvider(
      ocrProcessor: AgentIOSWebMediaOCRPipeline(
        contentReader: reader,
        recognizer: recognizer,
        nowMillis: { 1_200 }
      ),
      nowMillis: { 1_000 }
    )
    let definitions = AgentIOSWebMediaNativeToolCatalog.definitions(provider: provider)
    let ocrDefinition = try XCTUnwrap(definitions.first { $0.id == AgentIOSWebMediaNativeToolCatalog.ocrRecognizeContent })
    XCTAssertEqual(ocrDefinition.descriptor.availability.status, .available)
    XCTAssertEqual(ocrDefinition.provenanceMetadata["implementation"], "fake.vision_ocr")
    XCTAssertEqual(ocrDefinition.provenanceMetadata["content_reader_implementation"], "fake.file_reader")
    XCTAssertEqual(ocrDefinition.provenanceMetadata["recognition"], "vision_bounded_ocr")

    let registry = try AgentNativeToolRegistry().registerExecutables(
      AgentPhoneNativeToolCatalog.webMediaExecutableDefinitions(provider: provider)
    )
    let context = AgentNativeToolInvocationContext(
      grantedPermissions: [AgentIOSWebMediaNativeToolCatalog.contentUriPermission],
      grantedConsents: [AgentIOSWebMediaNativeToolCatalog.contentUriReadConsent]
    )
    let result = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.ocrRecognizeContent,
      input: [
        "content_uri": .string("file:///selected/capture.png"),
        "source_kind": .string("screenshot")
      ],
      context: context,
      hooks: AgentNativeToolInvocationHooks(nowMillis: { 1_000 })
    )

    XCTAssertTrue(result.isSuccess)
    XCTAssertEqual(result.output["text"], .string("Invoice Total"))
    XCTAssertEqual(result.output["content_uri"], .string("file:///selected/capture.png"))
    XCTAssertEqual(result.output["source_kind"], .string("screenshot"))
    XCTAssertEqual(result.output["script_hint"], .string("auto"))
    XCTAssertEqual(result.output["observed_at_epoch_ms"], .int(1_200))
    XCTAssertEqual(result.output["width"], .int(640))
    XCTAssertEqual(result.output["height"], .int(480))
    XCTAssertEqual(result.output["layout_mode"], .string("sparse"))
    let quality = try XCTUnwrap(doubleValue(result.output["quality_score"]))
    XCTAssertGreaterThan(quality, 0.80)
    XCTAssertLessThan(quality, 0.90)
    XCTAssertEqual(result.output["warnings"]?.arrayValue, [.string("low_resolution")])
    let lines = try XCTUnwrap(result.output["lines"]?.arrayValue)
    XCTAssertEqual(lines.first?.objectValue?["text"], .string("Invoice Total"))
    let blocks = try XCTUnwrap(result.output["blocks"]?.arrayValue)
    XCTAssertEqual(blocks.first?.objectValue?["line_count"], .int(1))
    XCTAssertEqual(result.metadata["ocr_implementation"], .string("fake.vision_ocr"))
    XCTAssertEqual(result.metadata["content_reader_implementation"], .string("fake.file_reader"))
    XCTAssertEqual(reader.capturedContentURI, "file:///selected/capture.png")
    XCTAssertEqual(reader.capturedMaxBytes, AgentIOSWebMediaNativeToolCatalog.maxOcrSourceBytes)
    XCTAssertEqual(recognizer.capturedContentType, "image/png")
    XCTAssertEqual(recognizer.capturedRequest?.scriptHint, "auto")
  }

  func testAgentIOSURLSessionWebMediaProviderRejectsUnsupportedOCRContentURI() throws {
    final class FakeOCRRecognizer: AgentIOSWebMediaOCRRecognizing {
      var implementationId = "fake.vision_ocr"
      var availability: AgentNativeToolAvailability = .available

      func recognize(
        content: AgentIOSWebMediaContent,
        request: AgentIOSWebMediaOCRRequest
      ) throws -> AgentIOSWebMediaOCRResult {
        throw AgentIOSWebMediaOCRError.ocrEmptyResult
      }
    }

    let provider = AgentIOSURLSessionWebMediaToolProvider(
      ocrProcessor: AgentIOSWebMediaOCRPipeline(
        contentReader: AgentIOSFileWebMediaContentReader(),
        recognizer: FakeOCRRecognizer(),
        nowMillis: { 1_200 }
      ),
      nowMillis: { 1_000 }
    )
    let registry = try AgentNativeToolRegistry().registerExecutables(
      AgentPhoneNativeToolCatalog.webMediaExecutableDefinitions(provider: provider)
    )
    let result = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.ocrRecognizeContent,
      input: [
        "content_uri": .string("content://captures/1"),
        "source_kind": .string("image")
      ],
      context: AgentNativeToolInvocationContext(
        grantedPermissions: [AgentIOSWebMediaNativeToolCatalog.contentUriPermission],
        grantedConsents: [AgentIOSWebMediaNativeToolCatalog.contentUriReadConsent]
      ),
      hooks: AgentNativeToolInvocationHooks(nowMillis: { 1_000 })
    )

    XCTAssertEqual(result.status, .failed)
    XCTAssertEqual(result.error?.code, "unsupported_content_uri")
  }

  func testAgentIOSURLSessionWebMediaProviderManagesBrowserSessions() throws {
    final class FakeURLSessionWebTransport: AgentIOSURLSessionWebTransporting {
      var requests: [AgentIOSURLSessionWebRequest] = []
      var responses: [AgentIOSURLSessionWebResponse]
      var onNextRequest: (() -> Void)?

      init(responses: [AgentIOSURLSessionWebResponse]) {
        self.responses = responses
      }

      func execute(_ request: AgentIOSURLSessionWebRequest) throws -> AgentIOSURLSessionWebResponse {
        requests.append(request)
        let callback = onNextRequest
        onNextRequest = nil
        callback?()
        guard !responses.isEmpty else {
          throw AgentIOSURLSessionWebError.transportFailed("missing fake response")
        }
        return responses.removeFirst()
      }
    }

    func response(url: String, body: String, partial: Bool = false) -> AgentIOSURLSessionWebResponse {
      AgentIOSURLSessionWebResponse(
        statusCode: 200,
        finalURL: URL(string: url)!,
        headers: ["content-type": "text/html; charset=utf-8"],
        body: Data(body.utf8),
        retrievedAtEpochMillis: 1_100,
        isPartial: partial
      )
    }

    let transport = FakeURLSessionWebTransport(responses: [
      response(url: "https://galaxyssi.example/first", body: "<h1>First</h1><script>hidden()</script>"),
      response(url: "https://galaxyssi.example/second", body: """
        <h1>Second</h1><a href="/public?page=2&amp;token=private-token#private-fragment">Next page</a>
        <a href="https://127.0.0.1/hidden">Local</a>
        <a href="https://user:password@galaxyssi.example/private">Auth</a>
        <script>let html = '<a href="/fake">Fake link</a>'</script>
        """, partial: true),
      response(url: "https://galaxyssi.example/first", body: "<h1>First, read again</h1>")
    ])
    let provider = AgentIOSURLSessionWebMediaToolProvider(
      transport: transport,
      browserSessions: AgentIOSURLSessionBrowserSessionStore(),
      nowMillis: { 1_000 }
    )
    let definitions = AgentIOSWebMediaNativeToolCatalog.definitions(provider: provider)
    let createDefinition = try XCTUnwrap(definitions.first { $0.id == AgentIOSWebMediaNativeToolCatalog.browserSessionCreate })
    XCTAssertEqual(createDefinition.descriptor.availability.status, .available)

    let registry = try AgentNativeToolRegistry().registerExecutables(
      AgentPhoneNativeToolCatalog.webMediaExecutableDefinitions(provider: provider)
    )
    var context = AgentNativeToolInvocationContext(
      invocationId: "create",
      sessionId: "ios-session",
      conversationId: "conversation-1",
      turnId: "turn-1",
      callerId: "agent-a",
      grantedPermissions: [
        AgentIOSWebMediaNativeToolCatalog.publicHttpsNetworkPermission,
        AgentIOSWebMediaNativeToolCatalog.browserSessionPermission
      ],
      grantedConsents: [
        AgentIOSWebMediaNativeToolCatalog.publicWebConsent,
        AgentIOSWebMediaNativeToolCatalog.browserSessionConsent
      ],
      attributes: ["recovery_task_id": "task-1"]
    )
    let hooks = AgentNativeToolInvocationHooks(nowMillis: { 1_000 })

    let created = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.browserSessionCreate,
      input: ["url": .string("https://galaxyssi.example/first")],
      context: context,
      hooks: hooks
    )
    let browserId = try XCTUnwrap(created.output["browser_id"]?.stringValue)
    context.invocationId = "navigate"
    let navigateDescriptor = try XCTUnwrap(definitions.first {
      $0.id == AgentIOSWebMediaNativeToolCatalog.browserSessionNavigate
    }?.descriptor)
    let navigationInput: AgentMcpJSONObject = [
      "browser_id": .string(browserId), "url": .string("https://galaxyssi.example/second")
    ]
    let changedInput: AgentMcpJSONObject = [
      "browser_id": .string(browserId), "url": .string("https://galaxyssi.example/changed")
    ]
    let duplicate = AgentNativeToolInvocation(descriptor: navigateDescriptor, input: changedInput, context: context,
      startedAtEpochMillis: 1_000, deadlineEpochMillis: 5_000, nowMillis: { 1_000 },
      cancellationRequested: { false }, progressReporter: { _, _ in })
    var statusContext = context
    statusContext.invocationId = "observe-running"
    let runningContext = statusContext
    transport.onNextRequest = {
      let running = registry.invoke(AgentIOSWebMediaNativeToolCatalog.browserSessionOperationStatus,
        input: ["request_id": .string("navigate")], context: runningContext, hooks: hooks)
      XCTAssertEqual(running.output["state"], .string("running"))
      XCTAssertEqual(running.output["next_action"], .string("observe_or_wait"))
      let rejected = provider.invoke(operation: .browserSessionNavigate, input: changedInput, invocation: duplicate)
      XCTAssertEqual(rejected.error?.code, "browser_request_id_reused")
      XCTAssertEqual(rejected.error?.details["request_id"], .string("navigate"))
    }
    let navigated = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.browserSessionNavigate,
      input: navigationInput,
      context: context,
      hooks: hooks
    )
    let requestID = try XCTUnwrap(navigated.output["request_id"]?.stringValue)
    let rejected = provider.invoke(operation: .browserSessionNavigate, input: changedInput, invocation: duplicate)
    XCTAssertEqual(rejected.error?.code, "browser_request_id_reused")
    context.invocationId = "status"
    let status = registry.invoke(AgentIOSWebMediaNativeToolCatalog.browserSessionOperationStatus,
      input: ["request_id": .string(requestID)], context: context, hooks: hooks)
    var otherTurn = context
    otherTurn.turnId = "foreign"
    let foreign = registry.invoke(AgentIOSWebMediaNativeToolCatalog.browserSessionOperationStatus,
      input: ["request_id": .string(requestID)], context: otherTurn, hooks: hooks)
    XCTAssertEqual(transport.requests.count, 2, "Status lookup must not request the page again.")
    context.invocationId = "back"
    let back = registry.invoke(AgentIOSWebMediaNativeToolCatalog.browserSessionBack,
      input: ["browser_id": .string(browserId)], context: context, hooks: hooks)
    context.invocationId = "no-previous-page"
    let noPrevious = registry.invoke(AgentIOSWebMediaNativeToolCatalog.browserSessionBack,
      input: ["browser_id": .string(browserId)], context: context, hooks: hooks)
    context.invocationId = "status-rejected"
    let preDispatchFailure = registry.invoke(AgentIOSWebMediaNativeToolCatalog.browserSessionOperationStatus,
      input: ["request_id": .string("no-previous-page")], context: context, hooks: hooks)
    context.invocationId = "missing-response"
    let unobserved = registry.invoke(AgentIOSWebMediaNativeToolCatalog.browserSessionNavigate,
      input: navigationInput, context: context, hooks: hooks)
    context.invocationId = "status-unobserved"
    let uncertainFailure = registry.invoke(AgentIOSWebMediaNativeToolCatalog.browserSessionOperationStatus,
      input: ["request_id": .string("missing-response")], context: context, hooks: hooks)
    context.invocationId = "close"
    let closed = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.browserSessionClose,
      input: ["browser_id": .string(browserId)],
      context: context,
      hooks: hooks
    )
    context.invocationId = "after-close"
    let afterClose = registry.invoke(
      AgentIOSWebMediaNativeToolCatalog.browserSessionNavigate,
      input: [
        "browser_id": .string(browserId),
        "url": .string("https://galaxyssi.example/third")
      ],
      context: context,
      hooks: hooks
    )

    XCTAssertTrue(created.isSuccess)
    XCTAssertTrue(browserId.hasPrefix("browser_session-"))
    XCTAssertEqual(created.output["current_url"], .string("https://galaxyssi.example/first"))
    XCTAssertEqual(created.output["history_count"], .int(1))
    XCTAssertEqual(created.output["text"]?.stringValue?.contains("First"), true)
    XCTAssertEqual(created.output["text"]?.stringValue?.contains("hidden"), false)
    XCTAssertEqual(created.metadata["tool_handle_contract"], .string("galaxyssi.tool-handle/1.0"))
    XCTAssertEqual(created.metadata["network_policy"], .string("public_https_urlsession_revalidated_v1"))

    XCTAssertTrue(navigated.isSuccess)
    XCTAssertEqual(navigated.output["current_url"], .string("https://galaxyssi.example/second"))
    XCTAssertEqual(navigated.output["history_count"], .int(2))
    XCTAssertEqual(navigated.output["text"]?.stringValue?.contains("Second"), true)
    XCTAssertEqual(navigated.output["navigation_completed"], .bool(false))
    XCTAssertEqual(navigated.output["next_action"], .string("use_observation"))
    XCTAssertEqual(navigated.output["business_success_verified"], .bool(false))
    let observation = try XCTUnwrap(navigated.output["observation"]?.objectValue)
    XCTAssertEqual(observation["revision"], .int(2))
    XCTAssertEqual(observation["partial"], .bool(true))
    XCTAssertEqual(observation["links"], .array([.object([
      "url": .string("https://galaxyssi.example/public?page=2"), "title": .string("Next page")
    ])]))
    XCTAssertNil(status.output["observation"])
    XCTAssertEqual(status.output["operation"], .string("navigate"))
    XCTAssertEqual(status.output["state"], .string("completed"))
    XCTAssertEqual(status.output["business_success_verified"], .bool(false))
    XCTAssertEqual(foreign.output["state"], .string("unknown"))
    XCTAssertNil(foreign.output["operation"])
    XCTAssertTrue(back.isSuccess)
    XCTAssertEqual(back.output["current_url"], .string("https://galaxyssi.example/first"))
    XCTAssertEqual(back.output["history_count"], .int(1))
    XCTAssertEqual(back.output["revision"], .int(3))
    XCTAssertEqual(back.output["observation"]?.objectValue?.string("text"), "First, read again")
    XCTAssertEqual(noPrevious.error?.code, "browser_no_previous_page")
    XCTAssertEqual(preDispatchFailure.output["state"], .string("failed"))
    XCTAssertEqual(preDispatchFailure.output["executed"], .bool(false))
    XCTAssertEqual(preDispatchFailure.output["outcome_unknown"], .bool(false))
    XCTAssertEqual(unobserved.error?.details["request_id"], .string("missing-response"))
    XCTAssertEqual(uncertainFailure.output["state"], .string("failed"))
    XCTAssertEqual(uncertainFailure.output["outcome_unknown"], .bool(true))
    XCTAssertNil(uncertainFailure.output["executed"])
    XCTAssertFalse(AgentMcpJSONCodec.stringify(uncertainFailure.output).contains("missing fake response"))

    XCTAssertTrue(closed.isSuccess)
    XCTAssertEqual(closed.output["browser_id"], .string(browserId))
    XCTAssertEqual(closed.output["closed"], .bool(true))
    XCTAssertEqual(afterClose.status, .failed)
    XCTAssertEqual(afterClose.error?.code, "tool_handle_not_found")
    XCTAssertEqual(transport.requests.count, 4)
    XCTAssertTrue(transport.requests.allSatisfy(\.allowsPartialBody))
  }

  private func doubleValue(_ value: AgentMcpJSONValue?) -> Double? {
    guard case .double(let double) = value else {
      return nil
    }
    return double
  }
}

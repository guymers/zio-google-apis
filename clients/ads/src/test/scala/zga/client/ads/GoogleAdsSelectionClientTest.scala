package zga.client.ads

import com.google.auth.oauth2.AccessToken
import com.google.auth.oauth2.GoogleCredentials
import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import zga.client.ZChannel
import zga.client.ads.auth.AdsAuthentication
import zga.common.MessageCodec
import zga.common.Selection
import zga.common.Selection.*
import zga.google.ads.common.AdTextAsset
import zga.google.ads.common.KeywordInfo
import zga.google.ads.enums.CampaignStatusEnum.CampaignStatus
import zga.google.ads.resources.Ad
import zga.google.ads.resources.AdGroupCriterion
import zga.google.ads.resources.Campaign
import zga.google.ads.resources.CustomerAssetSet
import zga.google.ads.services.GoogleAdsRow
import zga.google.ads.services.MetricAttributes
import zga.google.ads.services.SearchGoogleAdsRequest
import zga.google.ads.services.SearchGoogleAdsResponse
import zga.google.ads.services.SearchGoogleAdsStreamRequest
import zga.google.ads.services.SearchGoogleAdsStreamResponse
import zga.google.protobuf.FieldMask
import zio.Chunk
import zio.test.Assertion.*
import zio.test.ZIOSpecDefault
import zio.test.assert
import zio.test.assertTrue

import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit
import scala.io.Source
import scala.util.Using

object GoogleAdsSelectionClientTest extends ZIOSpecDefault {

  private case class Keyword(
    campaignId: Option[Long],
    status: Option[CampaignStatus],
    text: Option[String],
    cost: BigDecimal,
  )

  private val keyword = Selection[GoogleAdsRow] { row =>
    Keyword(
      campaignId = row.campaign.?.id,
      status = row.campaign.?.status,
      text = row.adGroupCriterion.?.criterion.when[AdGroupCriterion.Criterion.Keyword].?.value.text,
      cost = BigDecimal(row.metrics.?.costMicros.getOrElse(0L)) / 1000000,
    )
  }

  private val fieldMask = FieldMask(paths = Chunk("campaign.id"))
  private val rows = Chunk(row(1L, "one", 1500000L), row(2L, "two", 0L))
  private val keywords = Chunk(
    Keyword(Some(1L), Some(CampaignStatus.ENABLED), Some("one"), BigDecimal("1.5")),
    Keyword(Some(2L), Some(CampaignStatus.ENABLED), Some("two"), BigDecimal(0)),
  )

  override val spec = suite("GoogleAdsSelectionClient")(
    test("campaign status distinguishes a missing campaign from an empty campaign") {
      val status: Selection[GoogleAdsRow, Option[CampaignStatus]] = Selection[GoogleAdsRow](_.campaign.?.status)
      assertTrue(
        status.parseFrom(Array.emptyByteArray) == None,
        status.parseFrom(message(2, Array.emptyByteArray)) == Some(CampaignStatus.UNSPECIFIED),
      )
    },
    test("select builds a GAQL SELECT clause in the order the selection reads the fields") {
      assertTrue(
        GoogleAdsSelectionClient.select(keyword) == Right("SELECT campaign.id, campaign.status, ad_group_criterion.keyword.text, metrics.cost_micros"),
      )
    },
    test("select expands a whole keyword to its selectable fields") {
      val selection = Selection[GoogleAdsRow](_.adGroupCriterion.?.criterion.when[AdGroupCriterion.Criterion.Keyword])
      assertTrue(GoogleAdsSelectionClient.select(selection) == Right("SELECT ad_group_criterion.keyword.match_type, ad_group_criterion.keyword.text"))
    },
    test("read a whole criterion and select only fields of its members") {
      val selection: Selection[GoogleAdsRow, Option[AdGroupCriterion.Criterion]] = Selection[GoogleAdsRow](_.adGroupCriterion.?.criterion)
      assert(GoogleAdsSelectionClient.gaqlFields(selection))(isRight(
        contains("ad_group_criterion.keyword.text") &&
        contains("ad_group_criterion.placement.url") &&
        contains("ad_group_criterion.age_range.type") &&
        not(contains("ad_group_criterion.status")) &&
        not(contains("ad_group_criterion.keyword")),
      )) && assertTrue(
        selection.parseFrom(Array.emptyByteArray) == None,
        selection.parseFrom(field(MessageCodec[GoogleAdsRow], rows.head)) == Some(AdGroupCriterion.Criterion.Keyword(KeywordInfo(text = Some("one")))),
      )
    },
    test("select resolves a nested field to its selectable parent") {
      assertTrue(GaqlFields.expand("recommendation.impact.base_metrics") == Right(List("recommendation.impact")))
    },
    test("selecting a message requests only the fields that GAQL exposes") {
      val selection = Selection[GoogleAdsRow](_.customerAssetSet)
      val assetSet = CustomerAssetSet(assetSet = "customers/1/assetSets/2")
      val decoded = selection.parseFrom(message(195, field(MessageCodec[CustomerAssetSet], assetSet)))
      assertTrue(
        decoded.map(_.customer) == Some(""),
        GoogleAdsSelectionClient.select(selection) == Right(
          "SELECT customer_asset_set.asset_set, customer_asset_set.resource_name, customer_asset_set.status",
        ),
      )
    },
    test("selecting an unsupported field explicitly fails the entire selection") {
      val selection = Selection[GoogleAdsRow](row => (row.campaign.?.id, row.customerAssetSet.?.customer))
      val unsupported = isLeft(containsString("customer_asset_set.customer"))
      assert(GoogleAdsSelectionClient.gaqlFields(selection))(unsupported) &&
      assert(GoogleAdsSelectionClient.select(selection))(unsupported)
    },
    test("selecting a campaign criterion omits fields already covered by location_group") {
      val selection = Selection[GoogleAdsRow](_.campaignCriterion)
      assert(GoogleAdsSelectionClient.gaqlFields(selection))(isRight(
        contains("campaign_criterion.location_group") &&
        not(contains("campaign_criterion.location_group.enable_customer_level_location_asset_set")),
      ))
    },
    test("a selectable child is kept unless its parent is also requested") {
      val parent = "campaign_criterion.location_group"
      val child = s"$parent.enable_customer_level_location_asset_set"
      assertTrue(
        GaqlFields.expand(child) == Right(List(child)),
        GaqlFields.removeRedundantFields(List(child, "campaign.id", parent, "campaign.id")) == List("campaign.id", parent),
      )
    },
    test("select has the fields read with another selection") {
      val campaign = Selection[Campaign](c => (c.id, c.name))
      val selection = Selection[GoogleAdsRow](row => (row.campaign.as(campaign), row.metrics.?.clicks))
      assertTrue(GoogleAdsSelectionClient.select(selection) == Right("SELECT campaign.id, campaign.name, metrics.clicks"))
    },
    test("select has a repeated field rather than the fields of its messages") {
      val headline = Selection[AdTextAsset](_.text)
      val selection = Selection[GoogleAdsRow] { row =>
        row.adGroupAd.?.ad.?.adData.when[Ad.AdData.ResponsiveSearchAd].?.value.headlines.as(headline)
      }
      assertTrue(GoogleAdsSelectionClient.select(selection) == Right("SELECT ad_group_ad.ad.responsive_search_ad.headlines"))
    },
    test("select requests every campaign field when the selection reads the campaign before applying map") {
      val fields = Using.resource(Source.fromResource(GaqlFields.resource))(_.getLines().filter(_.startsWith("campaign.")).toList)
      val campaign = Selection[GoogleAdsRow](_.campaign)
      val mapped = Selection[GoogleAdsRow](_.campaign.map(_.id))
      val id = Selection[GoogleAdsRow](_.campaign.?.id)
      assertTrue(
        fields.contains("campaign.id"),
        fields.contains("campaign.name"),
        GoogleAdsSelectionClient.gaqlFields(campaign) == Right(fields),
        GoogleAdsSelectionClient.gaqlFields(mapped) == Right(fields),
        GoogleAdsSelectionClient.select(id) == Right("SELECT campaign.id"),
      )
    },
    test("select has a message that is read whole") {
      val selection = Selection[GoogleAdsRow](_.recommendation.?.impact.map(_.baseMetrics))
      assertTrue(GoogleAdsSelectionClient.select(selection) == Right("SELECT recommendation.impact"))
    },
    test("select uses the proto name of a field whose name cannot be derived") {
      val selection = Selection[GoogleAdsRow](_.conversionAction.?.googleAnalytics4Settings.?.eventName)
      assertTrue(selection.fieldPaths == List("conversion_action.google_analytics_4_settings.event_name"))
    },
    test("search reads rows and the rest of the response") {
      val response = SearchGoogleAdsResponse(
        results = rows,
        nextPageToken = "next",
        totalResultsCount = 5L,
        fieldMask = Some(fieldMask),
        summaryRow = Some(rows(0)),
        queryResourceConsumption = 6L,
        metricAttributes = Chunk(MetricAttributes()),
      )
      val channel = new FakeChannel(List(MessageCodec[SearchGoogleAdsResponse].toByteArray(response)))
      for {
        result <- client(channel).search(SearchGoogleAdsRequest(customerId = "123", query = "query"), keyword)
      } yield {
        assertTrue(
          result == GoogleAdsSelectionClient.SearchResponse(
            results = keywords,
            nextPageToken = "next",
            totalResultsCount = 5L,
            fieldMask = Some(fieldMask),
            summaryRow = Some(keywords(0)),
            queryResourceConsumption = 6L,
            metricAttributes = Chunk(MetricAttributes()),
          ),
        ) &&
        assertTrue(channel.method == "google.ads.googleads.v26.services.GoogleAdsService/Search") &&
        assertTrue(channel.requestParams == "customer_id=123")
      }
    },
    test("search decodes each response with the row selection supplied for that call") {
      val ids = Selection[GoogleAdsRow](_.campaign.?.id)
      val response = SearchGoogleAdsResponse(results = rows)
      val channel = new FakeChannel(List(MessageCodec[SearchGoogleAdsResponse].toByteArray(response)))
      val selectionClient = client(channel)
      for {
        first <- selectionClient.search(SearchGoogleAdsRequest(customerId = "123", query = "query"), keyword)
        second <- selectionClient.search(SearchGoogleAdsRequest(customerId = "123", query = "query"), ids)
        third <- selectionClient.search(SearchGoogleAdsRequest(customerId = "123", query = "query"), keyword)
      } yield {
        assertTrue(first.results == keywords) &&
        assertTrue(second.results == Chunk(Some(1L), Some(2L))) &&
        assertTrue(third.results == keywords)
      }
    },
    test("searchStream reads rows and the rest of each response") {
      val first = SearchGoogleAdsStreamResponse(results = rows, fieldMask = Some(fieldMask), requestId = "request")
      val summary = SearchGoogleAdsStreamResponse(summaryRow = Some(rows(1)), requestId = "request", queryResourceConsumption = 6L)
      val channel = new FakeChannel(List(first, summary).map(MessageCodec[SearchGoogleAdsStreamResponse].toByteArray(_)))
      for {
        results <- client(channel).searchStream(SearchGoogleAdsStreamRequest(customerId = "123", query = "query"), keyword).runCollect
      } yield {
        assertTrue(
          results == Chunk(
            GoogleAdsSelectionClient.SearchStreamResponse(keywords, Some(fieldMask), None, "request", 0L, Chunk.empty),
            GoogleAdsSelectionClient.SearchStreamResponse(Chunk.empty, None, Some(keywords(1)), "request", 6L, Chunk.empty),
          ),
        ) &&
        assertTrue(channel.method == "google.ads.googleads.v26.services.GoogleAdsService/SearchStream") &&
        assertTrue(channel.requestParams == "customer_id=123")
      }
    },
  )

  // rows of the generated codecs, built from the fields' own messages so as not to depend on how they are split into parts
  private def row(id: Long, text: String, costMicros: Long): GoogleAdsRow = {
    import zga.google.ads.common.Metrics
    val bytes = message(2, field(MessageCodec[Campaign], Campaign.messageCodec.parseFrom(varint(59, id) ++ varint(5, 2)))) ++
      message(
        17,
        field(MessageCodec[AdGroupCriterion], AdGroupCriterion(criterion = Some(AdGroupCriterion.Criterion.Keyword(KeywordInfo(text = Some(text)))))),
      ) ++
      message(4, field(MessageCodec[Metrics], Metrics.messageCodec.parseFrom(varint(169, costMicros))))
    MessageCodec[GoogleAdsRow].parseFrom(bytes)
  }

  private def field[M](codec: MessageCodec[M], message: M) = codec.toByteArray(message)

  private def varint(number: Int, value: Long) = write(_.writeInt64(number, value))
  private def message(number: Int, bytes: Array[Byte]) = write(_.writeByteArray(number, bytes))
  private def write(f: com.google.protobuf.CodedOutputStream => Unit) = {
    val bytes = new java.io.ByteArrayOutputStream
    val output = com.google.protobuf.CodedOutputStream.newInstance(bytes)
    f(output)
    output.flush()
    bytes.toByteArray
  }

  private def client(channel: FakeChannel) = {
    val credentials = GoogleCredentials.create(new AccessToken("token", null))
    val auth = AdsAuthentication.fromGoogle(credentials, loginCustomerId = None, linkedCustomerId = None)
    GoogleAdsSelectionClient.create(AdsChannel(new ZChannel(channel)), auth, CallOptions.DEFAULT)
  }

  /**
   * Responds to every call with the encoded `responses`.
   */
  private final class FakeChannel(responses: List[Array[Byte]]) extends ManagedChannel {
    @volatile var method = ""
    @volatile var requestParams = ""

    override def newCall[Req, Res](descriptor: MethodDescriptor[Req, Res], options: CallOptions) = new ClientCall[Req, Res] {
      private var listener: ClientCall.Listener[Res] = null

      override def start(responseListener: ClientCall.Listener[Res], headers: Metadata) = {
        listener = responseListener
        method = descriptor.getFullMethodName
        requestParams = headers.get(Metadata.Key.of("x-goog-request-params", Metadata.ASCII_STRING_MARSHALLER))
      }
      override def request(numMessages: Int) = ()
      override def cancel(message: String, cause: Throwable) = ()
      override def sendMessage(message: Req) = ()
      override def halfClose() = {
        listener.onHeaders(new Metadata)
        responses.foreach(bytes => listener.onMessage(descriptor.parseResponse(new ByteArrayInputStream(bytes))))
        listener.onClose(Status.OK, new Metadata)
      }
    }

    override def authority() = "fake"
    override def shutdown() = this
    override def shutdownNow() = this
    override def isShutdown = false
    override def isTerminated = false
    override def awaitTermination(timeout: Long, unit: TimeUnit) = true
  }
}

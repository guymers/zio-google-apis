package zga.client.ads

import zga.google.ads.resources.GoogleAdsField
import zga.google.ads.services.SearchGoogleAdsFieldsResponse
import zio.Chunk
import zio.ZIO
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object RefreshGaqlFieldsTest extends ZIOSpecDefault {

  override val spec = suite("RefreshGaqlFields")(
    test("collects pages, excludes resources and sorts field names") {
      RefreshGaqlFields.fetch { request =>
        ZIO.attempt {
          request.pageToken match {
            case "" => SearchGoogleAdsFieldsResponse(
                results = Chunk(
                  field("campaign"),
                  field("campaign.status"),
                  field("campaign.hidden").copy(selectable = Some(false)),
                ),
                nextPageToken = "next",
                totalResultsCount = 4,
              )
            case "next" => SearchGoogleAdsFieldsResponse(
                results = Chunk(field("campaign.id")),
                totalResultsCount = 4,
              )
            case token => throw IllegalArgumentException(token)
          }
        }
      }.map(fields => assertTrue(fields == List("campaign.id", "campaign.status")))
    },
    test("rejects missing pages and repeated tokens") {
      val page = SearchGoogleAdsFieldsResponse(results = Chunk(field("campaign.id")), totalResultsCount = 2)
      for {
        incomplete <- RefreshGaqlFields.fetch(_ => ZIO.succeed(page)).either
        repeated <- RefreshGaqlFields.fetch(_ => ZIO.succeed(page.copy(nextPageToken = "next"))).either
      } yield assertTrue(incomplete.isLeft, repeated.isLeft)
    },
  )

  private def field(name: String) = GoogleAdsField(name = Some(name), selectable = Some(true))
}

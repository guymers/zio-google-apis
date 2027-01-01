# zio-google-apis

[![Maven Central](https://img.shields.io/maven-central/v/io.github.guymers/zga-shared_3)](https://central.sonatype.com/namespace/io.github.guymers)

Scala 3 [ZIO](https://zio.dev) gRPC clients for Google APIs. Requires Java 17 or later.

## Clients

Each client is a separate artifact:

```scala
libraryDependencies += "io.github.guymers" %% "<client>" % "<version>"
```

- [Ads](https://developers.google.com/google-ads/api/reference/rpc/v26/overview): `zga-ads`
- [Analytics Data](https://developers.google.com/analytics/devguides/reporting/data/v1) and [Analytics Admin](https://developers.google.com/analytics/devguides/config/admin/v1): `zga-analytics`
- [Cloud Error Reporting](https://docs.cloud.google.com/error-reporting/reference/rest): `zga-cloud-error-reporting`
- [Cloud Key Management (KMS)](https://docs.cloud.google.com/kms/docs/reference/rpc/google.cloud.kms.v1): `zga-cloud-kms`
- [Cloud Run](https://docs.cloud.google.com/run/docs/reference/rpc): `zga-cloud-run`
- [Cloud Spanner](https://docs.cloud.google.com/spanner/docs/reference/rpc): `zga-cloud-spanner`
- [Cloud Trace](https://docs.cloud.google.com/trace/docs/reference/v2/rpc/google.devtools.cloudtrace.v2): `zga-cloud-trace`
- [Merchant Center](https://developers.google.com/merchant/api): `zga-merchant`
- [Secret Manager](https://docs.cloud.google.com/secret-manager/docs/reference/rpc/google.cloud.secretmanager.v1): `zga-secret-manager`
- [Storage](https://docs.cloud.google.com/storage/docs/reference/rpc/google.storage.v2): `zga-storage`

## Examples

### Secret Manager

Accessing the latest version of a secret with Secret Manager, using [application default credentials](https://docs.cloud.google.com/docs/authentication/application-default-credentials):

```scala
import zga.auth.Credentials
import zga.client.secretmanager.SecretManagerChannel
import zga.client.secretmanager.SecretManagerClient
import zga.client.secretmanager.auth.SecretManagerAuthentication
import zga.google.cloud.secretmanager.AccessSecretVersionRequest

object Example extends zio.ZIOAppDefault {

  override val run = for {
    channel <- SecretManagerChannel.default
    googleCredentials <- Credentials.defaultGoogleCredentials
    auth = SecretManagerAuthentication.fromGoogle(googleCredentials)
    client = SecretManagerClient.create(channel, auth, io.grpc.CallOptions.DEFAULT)

    name = "projects/my-project/secrets/my-secret/versions/latest"
    response <- client.accessSecretVersion(AccessSecretVersionRequest(name))
    _ <- zio.ZIO.foreachDiscard(response.payload) { payload =>
      zio.Console.printLine(payload.data.toStringUtf8)
    }
  } yield ()
}
```

When credentials differ per call, create the client with `SecretManagerClient.unauthenticated(channel, options)` and call `.withAuth(auth)` for each request.

### Google Ads

`GoogleAdsSelectionClient` reads just the fields that are needed straight into your own type, without creating a `GoogleAdsRow`:

```scala
import zga.client.ads.GoogleAdsSelectionClient
import zga.common.Selection
import zga.common.Selection.*
import zga.google.ads.resources.AdGroupCriterion.Criterion
import zga.google.ads.services.GoogleAdsRow
import zga.google.ads.services.SearchGoogleAdsStreamRequest

case class Keyword(campaignId: Option[Long], text: Option[String], clicks: Long)
object Keyword {
  val selection = Selection[GoogleAdsRow] { row =>
    Keyword(
      campaignId = row.campaign.?.id,
      text = row.adGroupCriterion.?.criterion.when[Criterion.Keyword].?.value.text,
      clicks = row.metrics.?.clicks.getOrElse(0L),
    )
  }
}

// SELECT campaign.id, ad_group_criterion.keyword.text, metrics.clicks FROM keyword_view
val stream = GoogleAdsSelectionClient.select(Keyword.selection).map { clause =>
  val query = s"$clause FROM keyword_view"
  GoogleAdsSelectionClient.create(channel, auth, io.grpc.CallOptions.DEFAULT)
    .searchStream(SearchGoogleAdsStreamRequest(customerId, query), Keyword.selection)
}
```

`.?` returns `None` if any parent message is missing or if `.when` selects a different oneof member from the one present. For example, `row.campaign.?.status` returns `None` for a missing campaign and `Some(CampaignStatus.UNSPECIFIED)` for a present campaign with no status set. Optional fields such as `id` stay flat as `Option[Long]`. Repeated fields become `Option[Chunk[A]]`.

A `Selection` works for any generated message, though not every field can be selected: maps, proto2 closed enums and fields mapped to `java.time` enums are not supported.

Both `row.campaign` and `row.campaign.map(_.id)` request every selectable campaign field because `.map` runs after decoding. Use `row.campaign.?.id` to request only `campaign.id`.

#### Selecting a protobuf `oneof`

A protobuf `oneof` groups fields so that at most one member can be set in each message. Selecting the `oneof` directly requests all selectable fields of every member. Each row returns `Some` containing the active member, or `None` if no member is set.

For example, selecting `criterion` requests fields for keywords, placements and every other criterion type.

```scala
val criterion: Selection[GoogleAdsRow, Option[Criterion]] =
  Selection[GoogleAdsRow](_.adGroupCriterion.?.criterion)
```

Use `.when` to limit the selection to one member. For example, `row.adGroupCriterion.?.criterion.when[Criterion.Keyword].?.value.text` requests only `ad_group_criterion.keyword.text` and returns `None` for other criterion types.

#### Generating the GAQL SELECT clause

`fieldPaths` lists the protobuf fields a selection reads. The Ads client uses a bundled catalogue to translate those paths into fields that GAQL accepts. For example, GAQL requires you to request the two fields of a keyword individually.

```scala
val keyword = Selection[GoogleAdsRow](_.adGroupCriterion.?.criterion.when[Criterion.Keyword])

keyword.fieldPaths
// List("ad_group_criterion.keyword")

GoogleAdsSelectionClient.gaqlFields(keyword)
// Right(List("ad_group_criterion.keyword.match_type", "ad_group_criterion.keyword.text"))

GoogleAdsSelectionClient.select(keyword)
// Right("SELECT ad_group_criterion.keyword.match_type, ad_group_criterion.keyword.text")
```

Sometimes GAQL requires a parent field instead. To read `recommendation.impact.base_metrics`, the client requests `recommendation.impact`.

Selecting a message requests only the fields GAQL exposes. Any missing fields decode to their protobuf defaults. For example, in v26:

- `row.customerAssetSet` requests `asset_set`, `resource_name` and `status`. The `customer` field decodes to an empty string.
- `row.customerAssetSet.?.customer` explicitly requests `customer`. Both `gaqlFields` and `select` return `Left` because GAQL cannot request that field.

A `Right` result means the client found a GAQL field or set of fields for each path in `selection.fieldPaths`. To check whether Google Ads allows those fields together with your `FROM` resource, set `validateOnly = true` in `SearchGoogleAdsRequest`.

## Development

The clients' protos are symlinked out of the `submodules/googleapis` submodule, run `git submodule update --init` to fetch it.

### Refreshing the GAQL catalogue

Use a service account that has access to a Google Ads account. Save its JSON key at `~/.config/gcloud/zga-field-generator.json`, then run `adsFieldRefresh/run` in the sbt shell.

Review and commit the updated `clients/ads/src/main/resources/zga/client/ads/selectable-vNN.txt` file. When upgrading the API version, delete the previous version's catalogue.

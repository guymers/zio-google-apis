package zga.client.ads

import scala.collection.immutable.TreeSet
import scala.io.Source
import scala.util.Using

private[ads] object GaqlFields {

  private val service = GoogleAdsFieldClient.Grpc.METHOD_SEARCH_GOOGLE_ADS_FIELDS.getServiceName
  private val version = service.stripSuffix(".services.GoogleAdsFieldService").split('.').last
  private[ads] val resource = s"zga/client/ads/selectable-$version.txt"

  private lazy val selectable = Using.resource(Source.fromResource(resource)) { source =>
    TreeSet.from(source.getLines())
  }

  private def ancestors(path: String): Iterator[String] =
    path.indices.reverseIterator.filter(i => path(i) == '.').map(i => path.take(i))

  def removeRedundantFields(fields: Seq[String]): List[String] = {
    val selected = fields.toSet
    fields.iterator.distinct.filterNot(path => ancestors(path).exists(selected.contains)).toList
  }

  /**
   * Returns the GAQL fields needed to read the given protobuf path.
   *
   * To read `recommendation.impact.base_metrics`, select
   * `recommendation.impact`.
   *
   * To read `ad_group_criterion.keyword`, select both
   * `ad_group_criterion.keyword.text` and
   * `ad_group_criterion.keyword.match_type`.
   */
  def expand(path: String): Either[String, List[String]] = {
    if (selectable.contains(path)) {
      Right(List(path))
    } else {
      val prefix = path + "."
      val children = selectable.iteratorFrom(prefix).takeWhile(_.startsWith(prefix)).toList
      if (children.nonEmpty) {
        Right(children)
      } else {
        ancestors(path).find(selectable.contains).map(List(_)).toRight(s"no selectable Google Ads field for '$path' in $version")
      }
    }
  }
}

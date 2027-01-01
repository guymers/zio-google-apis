When updating the symlink to a new version also update:
- `zga.client.ads.error.AdsError.FailureKey`
- the benchmark's `google-ads-stubs-v*` dependency in build.sbt
- benchmark/src/main/scala/zga/benchmark/SearchGoogleAdsResponseBenchmark.scala

Then [refresh the GAQL catalogue](../../../../../../../../README.md#refreshing-the-gaql-catalogue) for the new API version.

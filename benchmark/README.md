# JMH benchmarks

## Google Ads search response

`benchmark/Jmh/run -i 10 -wi 5 -f 1 -t 2 zga.benchmark.SearchGoogleAdsResponseBenchmark`

### OpenJDK

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1
Benchmark                                         Mode  Cnt     Score    Error  Units
SearchGoogleAdsResponseBenchmark.decode           avgt   10  1228.616 ±  2.660  us/op
SearchGoogleAdsResponseBenchmark.decodeJava       avgt   10  1260.090 ±  7.122  us/op
SearchGoogleAdsResponseBenchmark.decodeSelection  avgt   10   122.283 ±  0.406  us/op
SearchGoogleAdsResponseBenchmark.encode           avgt   10   533.074 ±  6.297  us/op
SearchGoogleAdsResponseBenchmark.encodeJava       avgt   10  3498.375 ± 64.630  us/op
```

### GraalVM CE

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1+2-jvmci-25.6-b29
Benchmark                                         Mode  Cnt     Score    Error  Units
SearchGoogleAdsResponseBenchmark.decode           avgt   10   848.178 ±  1.682  us/op
SearchGoogleAdsResponseBenchmark.decodeJava       avgt   10  1169.216 ± 45.020  us/op
SearchGoogleAdsResponseBenchmark.decodeSelection  avgt   10   113.468 ±  0.205  us/op
SearchGoogleAdsResponseBenchmark.encode           avgt   10   869.472 ±  5.053  us/op
SearchGoogleAdsResponseBenchmark.encodeJava       avgt   10  3767.484 ± 27.157  us/op
```

## Spanner result set

`benchmark/Jmh/run -i 10 -wi 5 -f 1 -t 2 zga.benchmark.SpannerResultSetBenchmark`

### OpenJDK

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1
Benchmark                             Mode  Cnt    Score   Error  Units
SpannerResultSetBenchmark.decode      avgt   10  261.749 ± 0.887  us/op
SpannerResultSetBenchmark.decodeJava  avgt   10  367.890 ± 2.047  us/op
SpannerResultSetBenchmark.encode      avgt   10  280.078 ± 0.531  us/op
SpannerResultSetBenchmark.encodeJava  avgt   10  287.750 ± 0.745  us/op
```

### GraalVM CE

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1+2-jvmci-25.6-b29
Benchmark                             Mode  Cnt    Score   Error  Units
SpannerResultSetBenchmark.decode      avgt   10  253.079 ± 1.414  us/op
SpannerResultSetBenchmark.decodeJava  avgt   10  289.991 ± 0.351  us/op
SpannerResultSetBenchmark.encode      avgt   10  248.517 ± 0.369  us/op
SpannerResultSetBenchmark.encodeJava  avgt   10  261.392 ± 3.650  us/op
```

## Routing

`benchmark/Jmh/run -i 10 -wi 5 -f 1 -t 2 zga.benchmark.RoutingBenchmark`

### OpenJDK

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1
Benchmark                            Mode  Cnt    Score   Error  Units
RoutingBenchmark.multipleParameters  avgt   10  657.188 ± 2.668  ns/op
RoutingBenchmark.pathTemplate        avgt   10  319.811 ± 1.929  ns/op
RoutingBenchmark.wholeField          avgt   10  271.995 ± 2.024  ns/op
```

### GraalVM CE

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1+2-jvmci-25.6-b29
Benchmark                            Mode  Cnt    Score   Error  Units
RoutingBenchmark.multipleParameters  avgt   10  585.958 ± 2.132  ns/op
RoutingBenchmark.pathTemplate        avgt   10  210.014 ± 2.829  ns/op
RoutingBenchmark.wholeField          avgt   10  146.577 ± 0.237  ns/op
```

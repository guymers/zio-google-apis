
`benchmark/Jmh/run -i 10 -wi 5 -f 1 -t 2 zga.benchmark.SearchGoogleAdsResponseBenchmark`

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1
Benchmark                                    Mode  Cnt     Score    Error  Units
SearchGoogleAdsResponseBenchmark.decode      avgt   10  1249.166 ±  9.994  us/op
SearchGoogleAdsResponseBenchmark.decodeJava  avgt   10  1244.938 ±  5.635  us/op
SearchGoogleAdsResponseBenchmark.encode      avgt   10  1171.860 ± 37.225  us/op
SearchGoogleAdsResponseBenchmark.encodeJava  avgt   10  3525.002 ± 27.211  us/op
```

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1+2-jvmci-25.6-b29
Benchmark                                    Mode  Cnt     Score     Error  Units
SearchGoogleAdsResponseBenchmark.decode      avgt   10   750.168 ±  12.300  us/op
SearchGoogleAdsResponseBenchmark.decodeJava  avgt   10  1225.377 ±  55.670  us/op
SearchGoogleAdsResponseBenchmark.encode      avgt   10  1179.206 ± 134.553  us/op
SearchGoogleAdsResponseBenchmark.encodeJava  avgt   10  4025.601 ± 411.240  us/op
```

`benchmark/Jmh/run -i 10 -wi 5 -f 1 -t 2 zga.benchmark.SpannerResultSetBenchmark`

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1
Benchmark                             Mode  Cnt    Score    Error  Units
SpannerResultSetBenchmark.decode      avgt   10  287.774 ± 15.032  us/op
SpannerResultSetBenchmark.decodeJava  avgt   10  377.113 ±  5.475  us/op
SpannerResultSetBenchmark.encode      avgt   10  279.698 ± 13.469  us/op
SpannerResultSetBenchmark.encodeJava  avgt   10  292.866 ±  1.587  us/op
```

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1+2-jvmci-25.6-b29
Benchmark                             Mode  Cnt    Score   Error  Units
SpannerResultSetBenchmark.decode      avgt   10  227.355 ± 1.613  us/op
SpannerResultSetBenchmark.decodeJava  avgt   10  288.536 ± 3.589  us/op
SpannerResultSetBenchmark.encode      avgt   10  250.206 ± 8.094  us/op
SpannerResultSetBenchmark.encodeJava  avgt   10  262.279 ± 8.644  us/op
```

`benchmark/Jmh/run -i 10 -wi 5 -f 1 -t 2 zga.benchmark.RoutingBenchmark`

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1
Benchmark                            Mode  Cnt     Score    Error  Units
RoutingBenchmark.multipleParameters  avgt   10  1166.597 ± 13.664  ns/op
RoutingBenchmark.pathTemplate        avgt   10   793.117 ±  3.884  ns/op
RoutingBenchmark.wholeField          avgt   10   286.696 ±  3.652  ns/op
```

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1+2-jvmci-25.6-b29
Benchmark                            Mode  Cnt     Score   Error  Units
RoutingBenchmark.multipleParameters  avgt   10  1034.109 ± 2.286  ns/op
RoutingBenchmark.pathTemplate        avgt   10   533.558 ± 1.743  ns/op
RoutingBenchmark.wholeField          avgt   10   145.197 ± 4.456  ns/op
```

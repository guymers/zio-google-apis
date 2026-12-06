
`benchmark/Jmh/run -i 10 -wi 5 -f 1 -t 2 zga.benchmark.SearchGoogleAdsResponseBenchmark`

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1
Benchmark                                    Mode  Cnt     Score    Error  Units
SearchGoogleAdsResponseBenchmark.decode      avgt   10  1240.891 ±  2.201  us/op
SearchGoogleAdsResponseBenchmark.decodeJava  avgt   10  1270.497 ±  5.549  us/op
SearchGoogleAdsResponseBenchmark.encode      avgt   10  1168.722 ±  2.859  us/op
SearchGoogleAdsResponseBenchmark.encodeJava  avgt   10  3445.365 ± 28.028  us/op
```

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1+2-jvmci-25.6-b29
Benchmark                                    Mode  Cnt     Score    Error  Units
SearchGoogleAdsResponseBenchmark.decode      avgt   10   856.530 ± 12.261  us/op
SearchGoogleAdsResponseBenchmark.decodeJava  avgt   10  1321.668 ±  9.657  us/op
SearchGoogleAdsResponseBenchmark.encode      avgt   10  1209.539 ± 12.393  us/op
SearchGoogleAdsResponseBenchmark.encodeJava  avgt   10  3643.738 ± 15.979  us/op
```

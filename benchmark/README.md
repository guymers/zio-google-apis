
`benchmark/Jmh/run -i 10 -wi 5 -f 1 -t 2 zga.benchmark.SearchGoogleAdsResponseBenchmark`

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1
Benchmark                                    Mode  Cnt     Score    Error  Units
SearchGoogleAdsResponseBenchmark.decode      avgt   10  1274.501 ±  3.937  us/op
SearchGoogleAdsResponseBenchmark.decodeJava  avgt   10  1272.157 ±  4.507  us/op
SearchGoogleAdsResponseBenchmark.encode      avgt   10  1134.385 ±  2.773  us/op
SearchGoogleAdsResponseBenchmark.encodeJava  avgt   10  3421.744 ± 32.306  us/op
```

```
# JMH version: 1.37
# VM version: JDK 25.0.5.1, OpenJDK 64-Bit Server VM, 25.0.5.1+2-jvmci-25.6-b29
Benchmark                                    Mode  Cnt     Score    Error  Units
SearchGoogleAdsResponseBenchmark.decode      avgt   10   909.485 ± 93.069  us/op
SearchGoogleAdsResponseBenchmark.decodeJava  avgt   10  1326.270 ± 23.587  us/op
SearchGoogleAdsResponseBenchmark.encode      avgt   10  1211.421 ± 93.838  us/op
SearchGoogleAdsResponseBenchmark.encodeJava  avgt   10  3625.745 ± 34.516  us/op
```

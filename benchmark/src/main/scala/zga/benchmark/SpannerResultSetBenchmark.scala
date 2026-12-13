package zga.benchmark

import com.google.protobuf.ListValue
import com.google.protobuf.NullValue
import com.google.protobuf.Struct
import com.google.protobuf.Value
import com.google.spanner.v1.ResultSet as JavaResultSet
import com.google.spanner.v1.ResultSetMetadata
import com.google.spanner.v1.ResultSetStats
import com.google.spanner.v1.StructType
import com.google.spanner.v1.Type
import com.google.spanner.v1.TypeCode
import org.openjdk.jmh.annotations.*
import zga.benchmark.SpannerResultSetBenchmark.JavaResultSetState
import zga.benchmark.SpannerResultSetBenchmark.Page
import zga.common.MessageCodec
import zga.google.spanner.ResultSet

import java.util.concurrent.TimeUnit

/**
 * Encoding and decoding a Cloud Spanner query result set of 1000 rows: small
 * unsplit messages nested recursively through `google.protobuf.ListValue`,
 * `Value` oneofs, and `Struct` map fields, benchmarked against the
 * protobuf-java codecs.
 *
 * The bytes are built with protobuf-java so the input does not come from the
 * codec under test. Setup checks that decoding and re-encoding them produces an
 * equal protobuf-java message (map entry order in `Struct` may differ from
 * protobuf-java's).
 */
@State(Scope.Thread)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.MICROSECONDS)
class SpannerResultSetBenchmark {

  private val codec = MessageCodec[ResultSet]

  @Benchmark
  def encode(page: Page): Array[Byte] = codec.toByteArray(page.resultSet)

  @Benchmark
  def encodeJava(state: JavaResultSetState): Array[Byte] = state.resultSet.toByteArray

  @Benchmark
  def decode(page: Page): ResultSet = codec.parseFrom(page.bytes)

  @Benchmark
  def decodeJava(page: Page): JavaResultSet = JavaResultSet.parseFrom(page.bytes)
}

object SpannerResultSetBenchmark {

  @State(Scope.Benchmark)
  class Page {

    private[benchmark] val bytes = {
      val rowType = StructType.newBuilder
        .addFields(field("id", TypeCode.INT64))
        .addFields(field("name", TypeCode.STRING))
        .addFields(field("score", TypeCode.FLOAT64))
        .addFields(field("active", TypeCode.BOOL))
        .addFields(field("note", TypeCode.STRING))
        .addFields(
          StructType.Field.newBuilder
            .setName("tags")
            .setType(
              Type.newBuilder
                .setCode(TypeCode.ARRAY)
                .setArrayElementType(Type.newBuilder.setCode(TypeCode.STRING)),
            ),
        )
        .addFields(field("attributes", TypeCode.JSON))

      val builder = JavaResultSet.newBuilder
        .setMetadata(ResultSetMetadata.newBuilder.setRowType(rowType))
        .setStats(
          ResultSetStats.newBuilder
            .setRowCountExact(1000L)
            .setQueryStats(
              Struct.newBuilder
                .putFields("rows_returned", stringValue("1000"))
                .putFields("elapsed_time", stringValue("12.4 msecs"))
                .putFields("cpu_time", stringValue("8.1 msecs")),
            ),
        )

      (1 to 1000).foreach { i =>
        val note =
          if (i % 3 == 0) Value.newBuilder.setNullValue(NullValue.NULL_VALUE).build()
          else stringValue(s"Row note $i")
        val tags = Value.newBuilder
          .setListValue(
            ListValue.newBuilder
              .addValues(stringValue("production"))
              .addValues(stringValue(s"bucket-${i % 10}"))
              .addValues(stringValue(s"shard-${i % 4}")),
          )
          .build()
        val attributes = Value.newBuilder
          .setStructValue(
            Struct.newBuilder
              .putFields("region", stringValue("us-central1"))
              .putFields("tier", Value.newBuilder.setNumberValue((i % 5).toDouble).build())
              .putFields("verified", Value.newBuilder.setBoolValue(i % 2 == 0).build()),
          )
          .build()

        val _ = builder.addRows(
          ListValue.newBuilder
            .addValues(stringValue(i.toString))
            .addValues(stringValue(s"item-$i"))
            .addValues(Value.newBuilder.setNumberValue(i * 0.25d))
            .addValues(Value.newBuilder.setBoolValue(i % 2 == 0))
            .addValues(note)
            .addValues(tags)
            .addValues(attributes),
        )
      }
      builder.build().toByteArray
    }

    private val codec = MessageCodec[ResultSet]

    private[benchmark] val resultSet = codec.parseFrom(bytes)

    @Setup(Level.Trial)
    def checkSameEncoding(): Unit = {
      val expected = JavaResultSet.parseFrom(bytes)
      val roundTripped = JavaResultSet.parseFrom(codec.toByteArray(resultSet))
      if (resultSet.rows.length != 1000 || roundTripped != expected) {
        throw IllegalStateException("the result set does not round-trip to an equal protobuf-java message")
      }
    }
  }

  /**
   * protobuf-java memoizes the serialized size of a message once it has
   * computed it, so a second write is cheaper than the first. Each invocation
   * reads a fresh result set, as one that has just been received or built would
   * be. The state is its own, so that only this benchmark reads repeatedly.
   */
  @State(Scope.Thread)
  class JavaResultSetState {

    var resultSet: JavaResultSet = scala.compiletime.uninitialized

    @Setup(Level.Invocation)
    def read(page: Page): Unit = {
      resultSet = JavaResultSet.parseFrom(page.bytes)
    }
  }

  private def field(name: String, code: TypeCode) = {
    StructType.Field.newBuilder.setName(name).setType(Type.newBuilder.setCode(code))
  }

  private def stringValue(value: String) = Value.newBuilder.setStringValue(value).build()
}

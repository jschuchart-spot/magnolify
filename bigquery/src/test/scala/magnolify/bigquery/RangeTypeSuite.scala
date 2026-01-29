/*
 * Copyright 2025 Spotify AB
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package magnolify.bigquery

import com.fasterxml.jackson.databind.{ObjectMapper, SerializationFeature}
import com.google.api.services.bigquery.model.TableRow
import magnolify.shared.CaseMapper
import magnolify.test.MagnolifySuite
import org.joda.time as joda

import java.time._

// Test case classes with @BQRange annotation
@BQRange case class TimestampRange(start: Option[Instant], end: Option[Instant])
@BQRange case class DateRange(start: Option[LocalDate], end: Option[LocalDate])
@BQRange case class DateTimeRange(start: Option[LocalDateTime], end: Option[LocalDateTime])

@BQRange case class JodaTimestampRange(start: Option[joda.Instant], end: Option[joda.Instant])
@BQRange case class JodaDateRange(start: Option[joda.LocalDate], end: Option[joda.LocalDate])
@BQRange case class JodaDateTimeRange(
  start: Option[joda.LocalDateTime],
  end: Option[joda.LocalDateTime]
)

// Case class without @BQRange annotation (should generate STRUCT)
case class DateWindow(start: Option[LocalDate], end: Option[LocalDate])

class RangeTypeSuite extends MagnolifySuite {
  private val mapper = new ObjectMapper().disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)

  test("RANGE schema generation - TIMESTAMP") {
    val trf = TableRowField[TimestampRange]
    val schema = trf.fieldSchema(CaseMapper.identity)
    assertEquals(schema.getType, "RANGE<TIMESTAMP>")
    assertEquals(schema.getMode, "REQUIRED")
  }

  test("RANGE schema generation - DATE") {
    val trf = TableRowField[DateRange]
    val schema = trf.fieldSchema(CaseMapper.identity)
    assertEquals(schema.getType, "RANGE<DATE>")
    assertEquals(schema.getMode, "REQUIRED")
  }

  test("RANGE schema generation - DATETIME") {
    val trf = TableRowField[DateTimeRange]
    val schema = trf.fieldSchema(CaseMapper.identity)
    assertEquals(schema.getType, "RANGE<DATETIME>")
    assertEquals(schema.getMode, "REQUIRED")
  }

  test("Bounded TIMESTAMP range - round trip") {
    val now = Instant.parse("2024-01-01T12:00:00Z")
    val later = Instant.parse("2024-01-01T13:00:00Z")

    val range = TimestampRange(Some(now), Some(later))
    val trf = TableRowField[TimestampRange]
    val serialized = trf.to(range)(CaseMapper.identity)
    val deserialized = trf.fromAny(serialized)(CaseMapper.identity)

    assertEquals(deserialized, range)
  }

  test("Bounded DATE range - round trip") {
    val start = LocalDate.of(2024, 1, 1)
    val end = LocalDate.of(2024, 12, 31)

    val range = DateRange(Some(start), Some(end))
    val trf = TableRowField[DateRange]
    val serialized = trf.to(range)(CaseMapper.identity)
    val deserialized = trf.fromAny(serialized)(CaseMapper.identity)

    assertEquals(deserialized, range)
  }

  test("Bounded DATETIME range - round trip") {
    val start = LocalDateTime.of(2024, 1, 1, 9, 0)
    val end = LocalDateTime.of(2024, 1, 1, 17, 0)

    val range = DateTimeRange(Some(start), Some(end))
    val trf = TableRowField[DateTimeRange]
    val serialized = trf.to(range)(CaseMapper.identity)
    val deserialized = trf.fromAny(serialized)(CaseMapper.identity)

    assertEquals(deserialized, range)
  }

  test("Lower bounded range only") {
    val start = LocalDate.of(2024, 1, 1)
    val range = DateRange(Some(start), None)

    val trf = TableRowField[DateRange]
    val serialized = trf.to(range)(CaseMapper.identity)
    assertEquals(serialized.toString, "[2024-01-01, UNBOUNDED)")

    val deserialized = trf.fromAny(serialized)(CaseMapper.identity)
    assertEquals(deserialized, range)
  }

  test("Upper bounded range only") {
    val end = LocalDate.of(2024, 12, 31)
    val range = DateRange(None, Some(end))

    val trf = TableRowField[DateRange]
    val serialized = trf.to(range)(CaseMapper.identity)
    assertEquals(serialized.toString, "[UNBOUNDED, 2024-12-31)")

    val deserialized = trf.fromAny(serialized)(CaseMapper.identity)
    assertEquals(deserialized, range)
  }

  test("Fully unbounded range") {
    val range = DateRange(None, None)

    val trf = TableRowField[DateRange]
    val serialized = trf.to(range)(CaseMapper.identity)
    assertEquals(serialized.toString, "[UNBOUNDED, UNBOUNDED)")

    val deserialized = trf.fromAny(serialized)(CaseMapper.identity)
    assertEquals(deserialized, range)
  }

  test("Custom case class names work") {
    @BQRange case class MyCustomWindow(start: Option[Instant], end: Option[Instant])

    val now = Instant.parse("2024-01-01T12:00:00Z")
    val later = Instant.parse("2024-01-01T13:00:00Z")
    val window = MyCustomWindow(Some(now), Some(later))

    val trf = TableRowField[MyCustomWindow]
    assertEquals(trf.fieldSchema(CaseMapper.identity).getType, "RANGE<TIMESTAMP>")

    // Test round-trip
    val serialized = trf.to(window)(CaseMapper.identity)
    val deserialized = trf.fromAny(serialized)(CaseMapper.identity)
    assertEquals(deserialized, window)
  }

  test("Without @BQRange annotation - generates STRUCT not RANGE") {
    val trf = TableRowField[DateWindow]
    val schema = trf.fieldSchema(CaseMapper.identity)

    assertEquals(schema.getType, "STRUCT")
    import scala.jdk.CollectionConverters._
    assertEquals(schema.getFields.asScala.size, 2)
    assert(schema.getFields.asScala.exists(_.getName == "start"))
    assert(schema.getFields.asScala.exists(_.getName == "end"))
  }

  test("Without @BQRange - deserialization from RANGE works") {
    val start = LocalDate.of(2024, 1, 1)
    val end = LocalDate.of(2024, 12, 31)

    val range = DateRange(Some(start), Some(end))
    val annotatedTrf = TableRowField[DateRange]
    val unannotatedTrf = TableRowField[DateWindow]
    val serializedAsRange = annotatedTrf.to(range)(CaseMapper.identity)
    val deserialized = unannotatedTrf.fromAny(serializedAsRange)(CaseMapper.identity)

    assertEquals(deserialized.start, range.start)
    assertEquals(deserialized.end, range.end)
  }

  test("Without @BQRange - roundtrip as STRUCT works") {
    val start = LocalDate.of(2024, 1, 1)
    val end = LocalDate.of(2024, 12, 31)

    val range = DateWindow(Some(start), Some(end))
    val trf = TableRowField[DateWindow]
    val serialized = trf.to(range)(CaseMapper.identity)
    val deserialized = trf.fromAny(serialized)(CaseMapper.identity)

    assertEquals(deserialized, range)
  }

  testFail(TableRowField[InvalidRangeWrongFields])(
    "@BQRange case class magnolify.bigquery.InvalidRangeWrongFields must have fields named 'start' and 'end'"
  )

  testFail(TableRowField[InvalidRangeTooManyFields])(
    "@BQRange case class magnolify.bigquery.InvalidRangeTooManyFields must have exactly 2 fields, got 3"
  )

  testFail(TableRowField[InvalidRangeDifferingTypes])(
    "@BQRange case class magnolify.bigquery.InvalidRangeDifferingTypes has differing types for `start` and `end` fields."
  )

  test("JSON serialization compatibility") {
    val range = DateRange(Some(LocalDate.of(2024, 1, 1)), Some(LocalDate.of(2024, 12, 31)))
    val trf = TableRowField[DateRange]

    val tableRow = new TableRow().set("range", trf.to(range)(CaseMapper.identity))
    val json = mapper.writeValueAsString(tableRow)
    val parsed = mapper.readValue(json, classOf[TableRow])
    val deserialized = trf.fromAny(parsed.get("range"))(CaseMapper.identity)

    assertEquals(deserialized, range)
  }

  test("Joda-Time TIMESTAMP support") {
    val now = joda.Instant.now()
    val later = now.plus(3600000)
    val range = JodaTimestampRange(Some(now), Some(later))

    val trf = TableRowField[JodaTimestampRange]
    assertEquals(trf.fieldSchema(CaseMapper.identity).getType, "RANGE<TIMESTAMP>")

    val serialized = trf.to(range)(CaseMapper.identity)
    val deserialized = trf.fromAny(serialized)(CaseMapper.identity)

    assertEquals(deserialized, range)
  }

  test("Joda-Time DATE support") {
    val start = joda.LocalDate.parse("2024-01-01")
    val end = joda.LocalDate.parse("2024-12-31")
    val range = JodaDateRange(Some(start), Some(end))

    val trf = TableRowField[JodaDateRange]
    assertEquals(trf.fieldSchema(CaseMapper.identity).getType, "RANGE<DATE>")

    val serialized = trf.to(range)(CaseMapper.identity)
    val deserialized = trf.fromAny(serialized)(CaseMapper.identity)

    assertEquals(deserialized, range)
  }

  test("Joda-Time DATETIME support") {
    val start = joda.LocalDateTime.parse("2024-01-01T09:00:00")
    val end = joda.LocalDateTime.parse("2024-01-01T17:00:00")
    val range = JodaDateTimeRange(Some(start), Some(end))

    val trf = TableRowField[JodaDateTimeRange]
    assertEquals(trf.fieldSchema(CaseMapper.identity).getType, "RANGE<DATETIME>")

    val serialized = trf.to(range)(CaseMapper.identity)
    val deserialized = trf.fromAny(serialized)(CaseMapper.identity)

    assertEquals(deserialized, range)
  }

  test("Joda-Time Interval - bounded") {
    val start = joda.DateTime.parse("2024-01-01T12:00:00Z")
    val end = joda.DateTime.parse("2024-01-01T13:00:00Z")
    val interval = new joda.Interval(start, end)

    val trf = TableRowField[joda.Interval]
    val serialized = trf.to(interval)(CaseMapper.identity)
    val deserialized = trf.fromAny(serialized)(CaseMapper.identity)

    assertEquals(deserialized, interval)
  }

  test("Joda-Time Interval - round trip") {
    val start = joda.DateTime.parse("2024-06-01T09:00:00Z")
    val end = joda.DateTime.parse("2024-06-30T17:00:00Z")
    val interval = new joda.Interval(start, end)

    val trf = TableRowField[joda.Interval]
    val serialized = trf.to(interval)(CaseMapper.identity)
    val deserialized = trf.fromAny(serialized)(CaseMapper.identity)

    assertEquals(deserialized.getStart, start)
    assertEquals(deserialized.getEnd, end)
  }

  test("Joda-Time Interval - in case class") {
    case class Event(name: String, timeRange: joda.Interval)

    val start = joda.DateTime.parse("2024-01-01T09:00:00Z")
    val end = joda.DateTime.parse("2024-01-01T17:00:00Z")
    val event = Event("Conference", new joda.Interval(start, end))

    val trf = TableRowField[Event]
    val serialized = trf.to(event)(CaseMapper.identity)
    val deserialized = trf.fromAny(serialized)(CaseMapper.identity)

    assertEquals(deserialized, event)
  }

  test("Joda-Time Interval - schema validation") {
    val trf = TableRowField[joda.Interval]
    val schema = trf.fieldSchema(CaseMapper.identity)

    assertEquals(schema.getType, "RANGE<DATETIME>")
    assertEquals(schema.getMode, "REQUIRED")
  }
}

// Invalid test cases
@BQRange case class InvalidRangeWrongFields(begin: Option[Instant], finish: Option[Instant])
@BQRange case class InvalidRangeTooManyFields(
  start: Option[Instant],
  end: Option[Instant],
  extra: String
)
@BQRange case class InvalidRangeDifferingTypes(start: Option[Instant], end: Option[LocalDate])

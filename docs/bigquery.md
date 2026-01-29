# BigQuery

`TableRowType[T]` provides conversion between Scala type `T` and BigQuery `TableRow`. Custom support for type `T` can be added with an implicit instance of `TableRowField[T]`.

```scala mdoc:compile-only
import java.net.URI
case class Inner(long: Long, str: String, uri: URI)
case class Outer(inner: Inner)
val record = Outer(Inner(1L, "hello", URI.create("https://www.spotify.com")))

import magnolify.bigquery._
import com.google.api.services.bigquery.model.TableRow

// Encode custom type URI as String
implicit val uriField: TableRowField[URI] = TableRowField.from[String](URI.create)(_.toString)

val tableRowType = TableRowType[Outer]
val tableRow: TableRow = tableRowType.to(record)
val copy: Outer = tableRowType.from(tableRow)

// BigQuery TableSchema
val schema = tableRowType.schema
```

Additional `TableRowField[T]` instances for `Byte`, `Char`, `Short`, `Int`, `Float`, and enum-like types are available from `import magnolify.bigquery.unsafe._`. These conversions are unsafe due to potential overflow or encoding errors. See @ref:[EnumType](enums.md) for more details.

To populate BigQuery table and field `description`s, annotate the case class and its fields with the `@description` annotation.

```scala mdoc:compile-only
import magnolify.bigquery._

@description("My record")
case class Record(@description("int field") i: Int, @description("string field") s: String)
```

The `@description` annotation can also be extended to support custom format.

```scala mdoc:compile-only
import magnolify.bigquery._

class myDesc(description: String, version: Int)
  extends description(s"description: $description, version: $version")

@myDesc("My record", 2)
case class Record(@myDesc("int field", 1) i: Int, @myDesc("string field", 2) s: String)
```

To use a different field case format in target records, add an optional `CaseMapper` argument to `TableRowType`. The following example maps `firstName` & `lastName` to `first_name` & `last_name`.

```scala mdoc:compile-only
import magnolify.bigquery._
import magnolify.shared.CaseMapper
import com.google.common.base.CaseFormat

case class LowerCamel(firstName: String, lastName: String)

val toSnakeCase = CaseFormat.LOWER_CAMEL.converterTo(CaseFormat.LOWER_UNDERSCORE).convert _
val tableRowType = TableRowType[LowerCamel](CaseMapper(toSnakeCase))
tableRowType.to(LowerCamel("John", "Doe"))
```

## RANGE Types

`TableRowField` supports BigQuery's `RANGE` types for temporal ranges using custom case classes with the `@BQRange` annotation.

### Defining Range Types

Define your own case class with `start` and `end` fields and annotate it with `@BQRange`:

```scala mdoc:compile-only
import magnolify.bigquery._
import java.time._

@BQRange
case class TimestampRange(start: Option[Instant], end: Option[Instant])

@BQRange
case class DateRange(start: Option[LocalDate], end: Option[LocalDate])

@BQRange
case class DateTimeRange(start: Option[LocalDateTime], end: Option[LocalDateTime])

case class Event(
  id: Long,
  activeWindow: TimestampRange,    // RANGE<TIMESTAMP>
  scheduledDates: DateRange,        // RANGE<DATE>
  businessHours: DateTimeRange      // RANGE<DATETIME>
)

val trt = TableRowType[Event]
val event = Event(
  id = 1,
  activeWindow = TimestampRange(Some(Instant.now()), Some(Instant.now().plusSeconds(3600))),
  scheduledDates = DateRange(Some(LocalDate.of(2024, 1, 1)), Some(LocalDate.of(2024, 12, 31))),
  businessHours = DateTimeRange(Some(LocalDateTime.of(2024, 1, 1, 9, 0)), None) // Unbounded end
)

val tableRow = trt.to(event)
val copy = trt.from(tableRow)
```

**Requirements for `@BQRange` case classes:**
- Must have exactly 2 fields named `start` and `end`
- Both fields must be `Option[T]` where T is a supported temporal type:
  - `Instant` or `org.joda.time.Instant` → `RANGE<TIMESTAMP>`
  - `LocalDate` or `org.joda.time.LocalDate` → `RANGE<DATE>`
  - `LocalDateTime` or `org.joda.time.LocalDateTime` → `RANGE<DATETIME>`

### Reading from BigQuery

When reading from BigQuery, the `@BQRange` annotation is **not required**. Any case class with `start` and `end` fields will automatically deserialize from RANGE types:

```scala mdoc:compile-only
import magnolify.bigquery._
import java.time._

// No @BQRange annotation needed when reading
case class DateWindow(start: Option[LocalDate], end: Option[LocalDate])

case class Event(id: Long, window: DateWindow)

val trt = TableRowType[Event]
// Automatically deserializes RANGE<DATE> from BigQuery into DateWindow
val event = trt.from(tableRow)
```

### Writing to BigQuery

When writing to BigQuery, the `@BQRange` annotation is **required** to distinguish RANGE types from STRUCT types:

```scala mdoc:compile-only
import magnolify.bigquery._
import java.time._

// WITH @BQRange annotation → generates RANGE<DATE> schema
@BQRange
case class DateRange(start: Option[LocalDate], end: Option[LocalDate])

// WITHOUT @BQRange annotation → generates STRUCT with two DATE fields
case class DateRange(start: Option[LocalDate], end: Option[LocalDate])
```

### Joda-Time Support

Both `java.time` and `org.joda.time` types are supported:

```scala mdoc:compile-only
import magnolify.bigquery._
import org.joda.time._

@BQRange
case class JodaDateRange(start: Option[LocalDate], end: Option[LocalDate])

val range = JodaDateRange(
  Some(LocalDate.parse("2024-01-01")),
  Some(LocalDate.parse("2024-12-31"))
)
```

Additionally, `org.joda.time.Interval` has direct support for `RANGE<DATETIME>`:

```scala mdoc:compile-only
import magnolify.bigquery._
import org.joda.time.{DateTime, DateTimeZone, Interval}

case class Event(
  id: Long,
  timeWindow: Interval  // Maps directly to RANGE<DATETIME>
)

val trt = TableRowType[Event]
val event = Event(
  id = 1,
  timeWindow = new Interval(
    DateTime.parse("2024-01-01T00:00:00Z"),
    DateTime.parse("2024-12-31T23:59:59Z")
  )
)

// Serialize to BigQuery TableRow
val tableRow = trt(event)

// Deserialize back
val copy = trt(tableRow)
```

Note: `joda.Interval` requires both start and end to be valid `DateTime` values. For unbounded ranges (with `None` for start or end), use the `@BQRange` annotation approach shown above.

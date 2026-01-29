/*
 * Copyright 2019 Spotify AB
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

import java.util as ju
import com.google.api.services.bigquery.model.{TableFieldSchema, TableRow, TableSchema}
import com.google.common.io.BaseEncoding
import magnolia1.*
import magnolify.shared.{CaseMapper, Converter}
import magnolify.shims.FactoryCompat

import java.time.{Instant, LocalDate, LocalDateTime, LocalTime}
import org.joda.time as joda

import scala.collection.concurrent
import scala.annotation.{implicitNotFound, StaticAnnotation}
import scala.jdk.CollectionConverters.*
import scala.collection.compat.*

class description(description: String) extends StaticAnnotation with Serializable {
  override def toString: String = description
}

/**
 * Annotation to mark a case class as representing a BigQuery RANGE type.
 *
 * Requirements:
 *   - Case class must have exactly 2 fields named "start" and "end"
 *   - Both fields must be Option[T] where T is a supported temporal type
 *   - The RANGE subtype is inferred from the field type:
 *     - Option[Instant] or Option[joda.Instant] → RANGE<TIMESTAMP>
 *     - Option[LocalDate] or Option[joda.LocalDate] → RANGE<DATE>
 *     - Option[LocalDateTime] or Option[joda.LocalDateTime] → RANGE<DATETIME>
 *
 * Example:
 * {{{
 * @BQRange
 * case class DateRange(start: Option[LocalDate], end: Option[LocalDate])
 * }}}
 */
class BQRange extends StaticAnnotation with Serializable

sealed trait TableRowType[T] extends Converter[T, TableRow, TableRow] {
  def schema: TableSchema
  def description: String
  def selectedFields: Seq[String]

  def apply(v: TableRow): T = from(v)
  def apply(v: T): TableRow = to(v)
}

object TableRowType {

  implicit def apply[T: TableRowField]: TableRowType[T] = TableRowType(CaseMapper.identity)

  def apply[T](cm: CaseMapper)(implicit f: TableRowField[T]): TableRowType[T] = {
    f match {
      case r: TableRowField.Record[_] =>
        r.fieldSchema(cm) // fail fast on bad annotations
        new TableRowType[T] {
          private val caseMapper: CaseMapper = cm
          @transient override lazy val schema: TableSchema =
            new TableSchema().setFields(r.fieldSchema(caseMapper).getFields)

          override val selectedFields: Seq[String] = r.fields(cm)
          override val description: String = r.fieldSchema(caseMapper).getDescription
          override def from(v: TableRow): T = r.from(v)(caseMapper)
          override def to(v: T): TableRow = r.to(v)(caseMapper)
        }
      case _ =>
        throw new IllegalArgumentException(s"TableRowType can only be created from Record. Got $f")
    }
  }
}

sealed trait TableRowField[T] extends Serializable {
  type FromT
  type ToT

  @transient private lazy val schemaCache: concurrent.Map[ju.UUID, TableFieldSchema] =
    concurrent.TrieMap.empty

  protected def buildSchema(cm: CaseMapper): TableFieldSchema
  def fieldSchema(cm: CaseMapper): TableFieldSchema =
    schemaCache.getOrElseUpdate(cm.uuid, buildSchema(cm))

  def from(v: FromT)(cm: CaseMapper): T
  def to(v: T)(cm: CaseMapper): ToT

  def fromAny(v: Any)(cm: CaseMapper): T = from(v.asInstanceOf[FromT])(cm)
}

object TableRowField {
  sealed trait Aux[T, From, To] extends TableRowField[T] {
    override type FromT = From
    override type ToT = To
  }

  sealed trait Generic[T] extends Aux[T, Any, Any]
  sealed trait Record[T] extends Aux[T, ju.Map[String, AnyRef], TableRow] {
    def fields(cm: CaseMapper): Seq[String]
  }

  // ////////////////////////////////////////////////
  type Typeclass[T] = TableRowField[T]

  def join[T](caseClass: CaseClass[Typeclass, T]): TableRowField[T] = {
    // Check if this is a @BQRange annotated case class
    val isRange = caseClass.annotations.exists(_.isInstanceOf[BQRange])

    if (isRange) {
      // Validate structure: must have exactly 2 fields named "start" and "end"
      require(
        caseClass.parameters.size == 2,
        s"@BQRange case class ${caseClass.typeName.full} must have exactly 2 fields, got ${caseClass.parameters.size}"
      )

      val params = caseClass.parameters
      val startParam = params.find(_.label == "start")
      val endParam = params.find(_.label == "end")

      require(
        startParam.isDefined && endParam.isDefined,
        s"@BQRange case class ${caseClass.typeName.full} must have fields named 'start' and 'end'"
      )

      val start = startParam.get
      val end = endParam.get

      // Get the schema type from the start and end fields (should be Option[T])
      // The fields will have NULLABLE mode, and we need to extract the base type
      val startFieldSchema = start.typeclass.fieldSchema(CaseMapper.identity)
      val startBaseType = startFieldSchema.getType

      val endFieldSchema = end.typeclass.fieldSchema(CaseMapper.identity)
      val endBaseType = endFieldSchema.getType

      // Validate that start and end have the same type
      require(
        startBaseType == endBaseType,
        s"@BQRange case class ${caseClass.typeName.full} has differing types for `start` and `end` fields."
      )

      // Map base type to RANGE type
      val rangeType = startBaseType match {
        case "TIMESTAMP" => "RANGE<TIMESTAMP>"
        case "DATE"      => "RANGE<DATE>"
        case "DATETIME"  => "RANGE<DATETIME>"
        case other       =>
          throw new IllegalArgumentException(
            s"@BQRange case class ${caseClass.typeName.full} has unsupported field type '$other'. " +
              s"Supported types: TIMESTAMP, DATE, DATETIME"
          )
      }

      // Return a Generic TableRowField that handles RANGE serialization
      new Generic[T] {
        override protected def buildSchema(cm: CaseMapper): TableFieldSchema =
          new TableFieldSchema().setType(rangeType).setMode("REQUIRED")

        override def from(v: Any)(cm: CaseMapper): T = {
          val (startStr, endStr) = TimestampConverter.parseRangeString(v.toString)

          caseClass.construct { p =>
            p.label match {
              case "start" =>
                // The typeclass is TableRowField[Option[T]], which expects Any and handles null as None
                start.typeclass.fromAny(startStr.orNull)(cm)
              case "end" =>
                end.typeclass.fromAny(endStr.orNull)(cm)
              case _ => throw new IllegalStateException(s"Unexpected field: ${p.label}")
            }
          }
        }

        override def to(v: T)(cm: CaseMapper): Any = {
          // Convert to strings using the typeclass
          // start.dereference(v) gives us Option[T], we pass that to the typeclass
          val startResult = start.typeclass.to(start.dereference(v))(cm)
          val startStr = Option(startResult).map(_.toString)

          val endResult = end.typeclass.to(end.dereference(v))(cm)
          val endStr = Option(endResult).map(_.toString)

          TimestampConverter.formatRangeString(startStr, endStr)
        }
      }
    } else if (caseClass.isValueClass) {
      val p = caseClass.parameters.head
      val tc = p.typeclass
      new TableRowField[T] {
        override type FromT = tc.FromT
        override type ToT = tc.ToT
        override protected def buildSchema(cm: CaseMapper): TableFieldSchema = tc.buildSchema(cm)
        override def from(v: FromT)(cm: CaseMapper): T = caseClass.construct(_ => tc.from(v)(cm))
        override def to(v: T)(cm: CaseMapper): ToT = tc.to(p.dereference(v))(cm)
      }
    } else {
      new Record[T] {
        override protected def buildSchema(cm: CaseMapper): TableFieldSchema = {
          // do not use a scala wrapper in the schema, so clone() works
          val fields = new ju.ArrayList[TableFieldSchema](caseClass.parameters.size)
          caseClass.parameters.foreach { p =>
            val f = p.typeclass
              .fieldSchema(cm)
              .clone()
              .setName(cm.map(p.label))
              .setDescription(
                getDescription(p.annotations, s"${caseClass.typeName.full}#${p.label}")
              )
            fields.add(f)
          }

          new TableFieldSchema()
            .setType("STRUCT")
            .setMode("REQUIRED")
            .setDescription(getDescription(caseClass.annotations, caseClass.typeName.full))
            .setFields(fields)
        }

        override def fields(cm: CaseMapper): Seq[String] = {
          for {
            p <- caseClass.parameters
            n = cm.map(p.label)
            f <- p.typeclass match {
              case r: Record[_] => r.fields(cm).map(child => n + "." + child)
              case _            => Seq(n)
            }
          } yield f
        }

        // Check if this Record is RANGE-compatible (has exactly 2 fields named "start" and "end")
        private val isRangeCompatible: Boolean = {
          caseClass.parameters.size == 2 &&
          caseClass.parameters.exists(_.label == "start") &&
          caseClass.parameters.exists(_.label == "end")
        }

        override def fromAny(v: Any)(cm: CaseMapper): T = v match {
          // If input is a RANGE string and this case class is RANGE-compatible, parse it
          case s: String if isRangeCompatible && s.trim.startsWith("[") && s.trim.endsWith(")") =>
            val (startStr, endStr) = TimestampConverter.parseRangeString(s)
            // Create a synthetic map with "start" and "end" fields
            val map = new ju.HashMap[String, AnyRef]()
            map.put(cm.map("start"), startStr.orNull)
            map.put(cm.map("end"), endStr.orNull)
            from(map)(cm)
          case _ => super.fromAny(v)(cm)
        }

        override def from(v: ju.Map[String, AnyRef])(cm: CaseMapper): T =
          caseClass.construct { p =>
            val f = v.get(cm.map(p.label))
            if (f == null && p.default.isDefined) {
              p.default.get
            } else {
              p.typeclass.fromAny(f)(cm)
            }
          }

        override def to(v: T)(cm: CaseMapper): TableRow =
          caseClass.parameters.foldLeft(new TableRow) { (tr, p) =>
            val f = p.typeclass.to(p.dereference(v))(cm)
            if (f == null) tr else tr.set(cm.map(p.label), f)
          }

        private def getDescription(annotations: Seq[Any], name: String): String = {
          val descs = annotations.collect { case d: description => d.toString }
          require(descs.size <= 1, s"More than one @description annotation: $name")
          descs.headOption.orNull
        }
      }
    }
  }

  @implicitNotFound("Cannot derive TableRowField for sealed trait")
  private sealed trait Dispatchable[T]
  def split[T: Dispatchable](sealedTrait: SealedTrait[Typeclass, T]): TableRowField[T] = ???

  implicit def gen[T]: TableRowField[T] = macro Magnolia.gen[T]

  // ////////////////////////////////////////////////

  def apply[T](implicit f: TableRowField[T]): TableRowField[T] = f

  def xmap[U, T](f: U => T, t: T => U)(implicit trf: TableRowField[U]): TableRowField[T] =
    new Aux[T, trf.FromT, trf.ToT] {
      override def to(v: T)(cm: _root_.magnolify.shared.CaseMapper): trf.ToT = trf.to(t(v))(cm)
      override def from(v: trf.FromT)(cm: _root_.magnolify.shared.CaseMapper): T = f(
        trf.from(v)(cm)
      )
      override protected def buildSchema(cm: CaseMapper): TableFieldSchema = trf.buildSchema(cm)
    }

  def from[T]: FromWord[T] = new FromWord[T]

  class FromWord[T] {
    def apply[U](f: T => U)(g: U => T)(implicit trf: TableRowField[T]): TableRowField[U] =
      new TableRowField[U] {
        override type FromT = trf.FromT
        override type ToT = trf.ToT

        override protected def buildSchema(cm: CaseMapper): TableFieldSchema =
          trf.fieldSchema(cm)
        override def from(v: FromT)(cm: CaseMapper): U = f(trf.from(v)(cm))
        override def to(v: U)(cm: CaseMapper): ToT = trf.to(g(v))(cm)
      }
  }

  // ////////////////////////////////////////////////

  private def at[T](tpe: String)(f: Any => T)(g: T => Any): TableRowField[T] = new Generic[T] {
    override protected def buildSchema(cm: CaseMapper): TableFieldSchema =
      new TableFieldSchema().setType(tpe).setMode("REQUIRED")
    override def from(v: Any)(cm: CaseMapper): T = f(v)
    override def to(v: T)(cm: CaseMapper): Any = g(v)
  }

  implicit val trfBool: TableRowField[Boolean] = at[Boolean]("BOOL")(_.toString.toBoolean)(identity)
  implicit val trfLong: TableRowField[Long] = at[Long]("INT64")(_.toString.toLong)(identity)
  implicit val trfDouble: TableRowField[Double] =
    at[Double]("FLOAT64")(_.toString.toDouble)(identity)
  implicit val trfString: TableRowField[String] = at[String]("STRING")(_.toString)(identity)
  implicit val trfNumeric: TableRowField[BigDecimal] =
    at[BigDecimal]("NUMERIC")(NumericConverter.toBigDecimal)(NumericConverter.fromBigDecimal)
  implicit val trfBigNumeric: TableRowField[BigNumeric] =
    at[BigNumeric]("BIGNUMERIC")(v => BigNumeric(v.toString))(NumericConverter.fromBigNumeric)

  implicit val trfByteArray: TableRowField[Array[Byte]] =
    at[Array[Byte]]("BYTES")(x => BaseEncoding.base64().decode(x.toString))(x =>
      BaseEncoding.base64().encode(x)
    )

  import TimestampConverter._
  implicit val trfInstant: TableRowField[Instant] = at("TIMESTAMP")(toInstant)(fromInstant)
  implicit val trfDate: TableRowField[LocalDate] = at("DATE")(toLocalDate)(fromLocalDate)
  implicit val trfTime: TableRowField[LocalTime] = at("TIME")(toLocalTime)(fromLocalTime)
  implicit val trfDateTime: TableRowField[LocalDateTime] =
    at("DATETIME")(toLocalDateTime)(fromLocalDateTime)

  import magnolify.shared.Time._
  implicit val trfJodaInstant: TableRowField[joda.Instant] =
    xmap[Instant, joda.Instant](instantToJodaInstant, jodaInstantToInstant)
  implicit val trfJodaLocalDate: TableRowField[joda.LocalDate] =
    xmap[LocalDate, joda.LocalDate](localDateToJodaLocalDate, jodaLocalDateToLocalDate)
  implicit val trfJodaLocalTime: TableRowField[joda.LocalTime] =
    xmap[LocalTime, joda.LocalTime](localTimeToJodaLocalTime, jodaLocalTimeToLocalTime)
  implicit val trfJodaLocalDateTime: TableRowField[joda.LocalDateTime] =
    xmap[LocalDateTime, joda.LocalDateTime](
      localDateTimeToJodaLocalDateTime,
      jodaLocalDateTimeToLocalDateTime
    )

  implicit val trfJodaInterval: TableRowField[joda.Interval] = new Generic[joda.Interval] {
    override protected def buildSchema(cm: CaseMapper): TableFieldSchema =
      new TableFieldSchema().setType("RANGE<DATETIME>").setMode("REQUIRED")

    override def from(v: Any)(cm: CaseMapper): joda.Interval = {
      val (startStr, endStr) = TimestampConverter.parseRangeString(v.toString)
      val start =
        startStr.map(s => localDateTimeToJodaLocalDateTime(TimestampConverter.toLocalDateTime(s)))
      val end =
        endStr.map(s => localDateTimeToJodaLocalDateTime(TimestampConverter.toLocalDateTime(s)))
      localDateTimeTupleToJodaInterval((start, end))
    }

    override def to(v: joda.Interval)(cm: CaseMapper): Any = {
      val (start, end) = jodaIntervalToLocalDateTimeTuple(v)
      val startStr =
        start.map(jldt =>
          TimestampConverter.fromLocalDateTime(jodaLocalDateTimeToLocalDateTime(jldt)).toString
        )
      val endStr =
        end.map(jldt =>
          TimestampConverter.fromLocalDateTime(jodaLocalDateTimeToLocalDateTime(jldt)).toString
        )
      TimestampConverter.formatRangeString(startStr, endStr)
    }
  }

  implicit def trfOption[T](implicit f: TableRowField[T]): TableRowField[Option[T]] =
    new Aux[Option[T], f.FromT, f.ToT] {
      override protected def buildSchema(cm: CaseMapper): TableFieldSchema =
        f.fieldSchema(cm).clone().setMode("NULLABLE")
      override def from(v: f.FromT)(cm: CaseMapper): Option[T] =
        if (v == null) None else Some(f.from(v)(cm))
      override def to(v: Option[T])(cm: CaseMapper): f.ToT = v match {
        case None    => null.asInstanceOf[f.ToT]
        case Some(x) => f.to(x)(cm)
      }
    }

  implicit def trfIterable[T, C[_]](implicit
    f: TableRowField[T],
    ti: C[T] => Iterable[T],
    fc: FactoryCompat[T, C[T]]
  ): TableRowField[C[T]] =
    new Aux[C[T], ju.List[f.FromT], ju.List[f.ToT]] {
      override protected def buildSchema(cm: CaseMapper): TableFieldSchema =
        f.fieldSchema(cm).clone().setMode("REPEATED")
      override def from(v: ju.List[f.FromT])(cm: CaseMapper): C[T] = {
        val b = fc.newBuilder
        if (v != null) {
          b ++= v.asScala.iterator.map(f.from(_)(cm))
        }
        b.result()
      }

      override def to(v: C[T])(cm: CaseMapper): ju.List[f.ToT] =
        if (v.isEmpty) null else v.iterator.map(f.to(_)(cm)).toList.asJava
    }
}

private object NumericConverter {
  // https://cloud.google.com/bigquery/docs/reference/standard-sql/data-types#numeric-type
  private val MaxNumericPrecision = 38
  private val MaxNumericScale = 9

  def toBigDecimal(v: Any): BigDecimal = BigDecimal(v.toString)
  private[magnolify] def validate(
    name: String,
    v: BigDecimal,
    maxPrecision: Int,
    maxScale: Int
  ): Unit = {
    require(
      v.precision <= maxPrecision,
      s"Cannot encode $name $v: precision ${v.precision} > $maxPrecision"
    )
    require(v.scale <= maxScale, s"Cannot encode $name $v: scale ${v.scale} > $maxScale")
  }
  def fromBigDecimal(v: BigDecimal): Any = {
    validate("BigDecimal", v, MaxNumericPrecision, MaxNumericScale)
    v.toString()
  }
  def fromBigNumeric(v: BigNumeric): Any = {
    validate("BigNumeric", v.value, BigNumeric.MaxNumericPrecision, BigNumeric.MaxNumericScale)
    v.value.toString()
  }
}

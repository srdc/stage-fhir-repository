package srdc.stage.cds.service

import io.onfhir.Onfhir.actorSystem
import io.onfhir.cds.api.model.CdsResponse
import io.onfhir.cds.service.{BaseCdsService, CdsServiceContext, CdsServiceRequest}
import org.json4s.JsonAST.{JObject, JString}
import org.json4s.jackson.JsonMethods.parse
import org.json4s.jackson.Serialization.write
import org.json4s.{DefaultFormats, JValue}
import srdc.stage.cds.client.MLModelClient
import srdc.stage.cds.config.CdsConfig
import srdc.stage.cds.model.StageDiseases

import java.time.{LocalDate, Period}
import scala.concurrent.{ExecutionContext, Future}
import scala.io.Source
import scala.util.{Try, Using}

/**
 * CDS Service listing the diseases a risk prediction can be requested for, so that the user can choose them
 * before running risk_prediction (whose optional 'diseases' context then limits the ML service to these).
 *
 * The diseases are the ones the ML service's STAGE model predicts (shap-client `GET /models/stage/diseases`); their
 * groups and the sex of sex-specific cancers come from [[StageDiseases]], whose list is also the fallback when the
 * ML service cannot be reached. Sex-specific cancers are offered only for the matching patient gender; a disease
 * that has no model in the patient's stratum (e.g. Osteoporosis for men under 60) is simply not returned by the
 * ML service.
 *
 * For the risk questionnaire's validation, the response also describes the questions the models use (shap-client
 * `GET /models/stage/inputs` for the patient's sex/age stratum, mapped to the questionnaire's linkIds with
 * cds-conf/risk-prediction/questionnaire-model-inputs.json): per linkId the model input, the diseases whose model
 * uses it, and for numeric inputs the range the model was trained on (values outside are clipped to it).
 *
 * Response: one card whose 'detail' is a JSON document
 * {"source": ..., "diseases": [{"id", "name", "group"}],
 *  "inputs": {"stratum", "rangeSource", "questions": {linkId: {"input", "unit", "min", "max", "diseases", "category", "level"}}}}
 * ('level': "suggested" for lab results that are often not at hand at the visit, see SuggestedCategories;
 * "required" for the rest)
 * ('inputs' is missing when the ML service does not describe its inputs).
 */
class RiskPredictionDiseasesService(cdsServiceContext: CdsServiceContext) extends BaseCdsService(cdsServiceContext) {
  implicit val formats: DefaultFormats.type = DefaultFormats

  override def executeCds(cdsServiceRequest: CdsServiceRequest)(implicit ex: ExecutionContext): Future[CdsResponse] = {
    val responseBuilder = createResponse(cdsServiceRequest)
    Future {
      val patient = patientResource(cdsServiceRequest)
      val gender = patient.flatMap(stringField(_, "gender")).map(_.toLowerCase)
      val (source, names) = MLModelClient.getDiseases().filter(_.nonEmpty) match {
        case Some(deployed) => ("ML service", deployed)
        case None => ("built-in list (ML service not reachable)", StageDiseases.Known.map(_.name))
      }
      val diseases =
        names.map(StageDiseases.describe)
          .filter(d => d.sex.isEmpty || gender.isEmpty || d.sex == gender)
          .map(d => Map("id" -> d.name, "name" -> d.name, "group" -> d.group))
      val age = patient.flatMap(stringField(_, "birthDate")).flatMap(ageInYears)
      val inputs = questionInputs(gender.filter(g => g == "male" || g == "female"), age)
      val detail = write(Map("source" -> source, "diseases" -> diseases) ++ inputs.map("inputs" -> _))
      responseBuilder
        .withCard(_.loadCardWithPostTranslation("card-risk-prediction-diseases", "diseasesJson" -> detail))
        .cdsResponse
    }
  }

  /** The model inputs the risk questionnaire asks for, by linkId (None if the ML service does not describe them) */
  private def questionInputs(gender: Option[String], age: Option[Double])
                            (implicit ex: ExecutionContext): Option[Map[String, Any]] =
    for {
      modelInputs <- MLModelClient.getInputs(gender, age)
      links <- RiskPredictionDiseasesService.questionLinks
    } yield {
      val questions = modelInputs.inputs.flatMap { input =>
        links.get(input.name).map { linkId =>
          linkId -> (Map[String, Any]("input" -> input.name, "type" -> input.`type`, "diseases" -> input.diseases,
            "level" -> RiskPredictionDiseasesService.inputLevel(input.category)) ++
            input.min.map("min" -> _) ++ input.max.map("max" -> _) ++ input.unit.map("unit" -> _) ++
            input.category.map("category" -> _))
        }
      }.toMap
      Map[String, Any]("questions" -> questions) ++
        modelInputs.stratum.map("stratum" -> _) ++ modelInputs.range_source.map("rangeSource" -> _)
    }

  private def ageInYears(birthDate: String): Option[Double] =
    Try(LocalDate.parse(birthDate.take(10))).toOption
      .orElse(Try(LocalDate.parse(birthDate.take(7) + "-01")).toOption)
      .orElse(Try(LocalDate.parse(birthDate.take(4) + "-01-01")).toOption)
      .map(dob => Period.between(dob, LocalDate.now()).getYears.toDouble)

  /** The patient prefetch (a single resource or a list), if available */
  private def patientResource(cdsServiceRequest: CdsServiceRequest): Option[JValue] =
    cdsServiceRequest.prefetches.get("patient") match {
      case Some(list: List[_]) => list.headOption.collect { case p: JObject => p }
      case Some(p: JObject) => Some(p)
      case _ => None
    }

  private def stringField(resource: JValue, field: String): Option[String] =
    resource \ field match {
      case JString(value) => Some(value)
      case _ => None
    }
}

object RiskPredictionDiseasesService {
  implicit private val formats: DefaultFormats.type = DefaultFormats

  /**
   * UB feature categories of lab results: often not available at the visit and the model imputes them, so the form
   * suggests them rather than requiring them
   */
  val SuggestedCategories: Set[String] = Set("blood_marker", "urinalysis", "spirometry")

  def inputLevel(category: Option[String]): String =
    if (category.exists(SuggestedCategories.contains)) "suggested" else "required"

  /** STAGE model input name -> questionnaire linkId (read once; None if the file is missing or invalid) */
  lazy val questionLinks: Option[Map[String, String]] =
    Using(Source.fromFile(CdsConfig.riskPredictionModelInputsPath)(scala.io.Codec("UTF-8")))(_.mkString)
      .flatMap(text => Try((parse(text) \ "links").extract[Map[String, String]]))
      .fold(e => {
        println(s"[Risk prediction] Cannot read ${CdsConfig.riskPredictionModelInputsPath}: ${e.getMessage}")
        None
      }, Some(_))
}

package srdc.stage.cds.client

import akka.actor.ActorSystem
import akka.http.scaladsl.Http
import akka.http.scaladsl.model._
import akka.http.scaladsl.unmarshalling.Unmarshal
import org.json4s._
import org.json4s.jackson.JsonMethods._
import org.json4s.jackson.Serialization.write
import srdc.stage.cds.config.CdsConfig
import srdc.stage.cds.model.StageDiseases

import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

object MLModelClient {

  implicit val formats: DefaultFormats.type = DefaultFormats

  // Model name of the STAGE models in shap-client's generic API (/models/{model_name}/...): an alias of the deployed
  // model version (e.g. stage_v0_3_1)
  val StageModel = "stage"

  // shap-client requires at least one disease for local plots: the selected ones, or all deployed ones (defaultDiseases)
  case class LocalPlotRequest(
                               features: Map[String, Any],
                               patient_id: Option[String] = None,
                               diseases: Seq[String],
                               plot_types: Seq[String] = Seq("waterfall")
                             )

  // diseases: None = all diseases the model predicts
  case class PredictionRequest(
                                features: Map[String, Any],
                                patient_id: Option[String] = None,
                                diseases: Option[Seq[String]] = None,
                                include_shap: Boolean = true
                              )

  case class DiseasePrediction(
                                disease: String,
                                risk_score: Double
                              )

  case class FeatureShapValue(
                               name: String,
                               value: Option[Double],
                               shap_value: Double
                             )

  case class DiseaseShapExplanation(
                                     disease: String,
                                     base_value: Double,
                                     features: List[FeatureShapValue]
                                   )

  case class Metadata(
                       features_received: Int,
                       total_final_features: Int,
                       shap_included: Boolean
                     )

  case class PredictionResponse(
                                 patient_id: String,
                                 predictions: List[DiseasePrediction],
                                 local_shap: Option[List[DiseaseShapExplanation]],
                                 metadata: Option[Metadata]
                               )

  /**
   * Call the ML model for the selected diseases (default: all the model's diseases), with SHAP explanations
   */
  def getPredictionsWithPlots(
                      answers: Map[String, Option[Any]],
                      patientId: Option[String] = None,
                      mlServiceUrl: String = CdsConfig.mlServiceUrl,
                      diseases: Option[Seq[String]] = None
                    )(implicit system: ActorSystem, ec: ExecutionContext): Option[String] = {

    println(s"[ML Model] Calling ML service at $mlServiceUrl")
    println(s"[ML Model] Received ${answers.size} answers")

    // Flatten answers - take first value from each Seq
    val flatFeatures: Map[String, Any] = answers.flatMap {
      case (linkId, values) if values.nonEmpty =>
        val value = values.head
        val convertedValue = value match {
          case n: Number => n
          case s: String =>
            try {
              if (s.contains(".")) s.toDouble else s.toInt
            } catch {
              case _: NumberFormatException => s
            }
          case other => other
        }

        println(s"[ML Model] Feature $linkId = $convertedValue")
        Some(linkId -> convertedValue)
      case _ => None
    }

    println(s"[ML Model] Extracted ${flatFeatures.size} features")

    // Only the diseases the user selected (if any); otherwise all the model's diseases (the ML service skips the
    // ones the patient's stratum has no model for)
    val requestBody = LocalPlotRequest(features = flatFeatures, patient_id = patientId,
      diseases = diseases.filter(_.nonEmpty).getOrElse(defaultDiseases(mlServiceUrl)))

    val requestJson = write(requestBody)
    println(s"[ML Model] Request JSON: $requestJson")

    val httpRequest = HttpRequest(
      method = HttpMethods.POST,
      uri = s"$mlServiceUrl/models/$StageModel/plots/local",
      entity = HttpEntity(
        ContentTypes.`application/json`,
        requestJson
      )
    )

    try {
      println(s"[ML Model] Sending HTTP request...")
      val responseFuture: Future[HttpResponse] = Http().singleRequest(httpRequest)
      val response = Await.result(responseFuture, CdsConfig.mlServiceTimeout)

      println(s"[ML Model] Received response with status: ${response.status}")

      response.status match {
        case StatusCodes.OK =>
          val bodyFuture = Unmarshal(response.entity).to[String]
          Some(Await.result(bodyFuture, 10.seconds))
        case status =>
          val bodyFuture = Unmarshal(response.entity).to[String]
          val body = Await.result(bodyFuture, 10.seconds)
          println(s"[ML Model] Error response (${status.intValue()}): $body")
          None
      }
    } catch {
      case ex: Exception =>
        println(s"[ML Model] Exception calling ML service: ${ex.getMessage}")
        ex.printStackTrace()
        None
    }
  }

  /**
   * Call the ML model for the selected diseases (default: all the model's diseases), with SHAP explanations
   */
  def getPredictions(
                      answers: Map[String, Option[Any]],
                      patientId: Option[String] = None,
                      mlServiceUrl: String = CdsConfig.mlServiceUrl,
                      includeShap: Boolean = true
                    )(implicit system: ActorSystem, ec: ExecutionContext): Option[PredictionResponse] = {

    println(s"[ML Model] Calling ML service at $mlServiceUrl")
    println(s"[ML Model] Received ${answers.size} answers")

    // Flatten answers - take first value from each Seq
    val flatFeatures: Map[String, Any] = answers.flatMap {
      case (linkId, values) if values.nonEmpty =>
        val value = values.head
        val convertedValue = value match {
          case n: Number => n
          case s: String =>
            try {
              if (s.contains(".")) s.toDouble else s.toInt
            } catch {
              case _: NumberFormatException => s
            }
          case other => other
        }

        println(s"[ML Model] Feature $linkId = $convertedValue")
        Some(linkId -> convertedValue)
      case _ => None
    }

    println(s"[ML Model] Extracted ${flatFeatures.size} features")

    val requestBody = PredictionRequest(
      features = flatFeatures,
      patient_id = patientId,
      include_shap = includeShap
    )

    val requestJson = write(requestBody)
    println(s"[ML Model] Request JSON: $requestJson")

    val httpRequest = HttpRequest(
      method = HttpMethods.POST,
      uri = s"$mlServiceUrl/models/$StageModel/predict",
      entity = HttpEntity(
        ContentTypes.`application/json`,
        requestJson
      )
    )

    try {
      println(s"[ML Model] Sending HTTP request...")
      val responseFuture: Future[HttpResponse] = Http().singleRequest(httpRequest)
      val response = Await.result(responseFuture, CdsConfig.mlServiceTimeout)

      println(s"[ML Model] Received response with status: ${response.status}")

      response.status match {
        case StatusCodes.OK =>
          val bodyFuture = Unmarshal(response.entity).to[String]
          val body = Await.result(bodyFuture, 10.seconds)
          println(s"[ML Model] Response body length: ${body.length} chars")

          val json = parse(body)
          val predictions = json.extract[PredictionResponse]

          println(s"[ML Model] Successfully parsed predictions for ${predictions.predictions.length} diseases")

          // Log metadata if available
          predictions.metadata.foreach { meta =>
            println(s"[ML Model] Metadata: ${meta.features_received}/${meta.total_final_features} features mapped")
          }

          // Log top 3 highest risk diseases
          val topRisks = predictions.predictions
            .sortBy(-_.risk_score)  // Changed from risk_probability
            .take(14)

          if (topRisks.exists(_.risk_score > 0)) {
            println(s"[ML Model] Risks:")
            topRisks.foreach { pred =>
              println(s"   - ${pred.disease}: ${(pred.risk_score * 100).formatted("%.2f")}%")

              // Log SHAP info if available
              if (includeShap && predictions.local_shap.isDefined) {
                predictions.local_shap.get
                  .find(_.disease == pred.disease)
                  .foreach { shapExp =>
                    println(s"     Base value: ${shapExp.base_value}")
                    println(s"     Top contributing factors:")

                    // Get top 5 features by absolute SHAP value
                    val topFeatures = shapExp.features
                      .filter(_.value.isDefined)  // Only include non-missing features
                      .sortBy(f => -Math.abs(f.shap_value))
                      .take(5)

                    topFeatures.foreach { feat =>
                      val impact = if (feat.shap_value > 0) "increases" else "decreases"
                      println(s"       - ${feat.name} = ${feat.value.get}: SHAP = ${feat.shap_value} ($impact risk)")
                    }
                  }
              }
            }
          }

          Some(predictions)

        case status =>
          val bodyFuture = Unmarshal(response.entity).to[String]
          val body = Await.result(bodyFuture, 10.seconds)
          println(s"[ML Model] Error response (${status.intValue()}): $body")
          None
      }
    } catch {
      case ex: Exception =>
        println(s"[ML Model] Exception calling ML service: ${ex.getMessage}")
        ex.printStackTrace()
        None
    }
  }

  /**
   * Helper method to get high-risk diseases (you define threshold)
   */
  def getHighRiskDiseases(response: PredictionResponse, threshold: Double = 0.30): List[DiseasePrediction] = {
    response.predictions.filter(_.risk_score >= threshold)
  }

  /**
   * Helper method to get medium-risk diseases
   */
  def getMediumRiskDiseases(response: PredictionResponse,
                            lowThreshold: Double = 0.15,
                            highThreshold: Double = 0.30): List[DiseasePrediction] = {
    response.predictions.filter(p => p.risk_score >= lowThreshold && p.risk_score < highThreshold)
  }

  /**
   * Helper method to get low-risk diseases
   */
  def getLowRiskDiseases(response: PredictionResponse, threshold: Double = 0.15): List[DiseasePrediction] = {
    response.predictions.filter(_.risk_score < threshold)
  }

  /**
   * Get predictions sorted by risk (highest first)
   */
  def getSortedByRisk(response: PredictionResponse): List[DiseasePrediction] = {
    response.predictions.sortBy(-_.risk_score)
  }

  /**
   * Get SHAP explanation for a specific disease
   */
  def getShapExplanationForDisease(response: PredictionResponse, disease: String): Option[DiseaseShapExplanation] = {
    response.local_shap.flatMap(_.find(_.disease == disease))
  }

  /**
   * Get the most influential features for a specific disease (by SHAP value)
   */
  def getTopFeaturesForDisease(response: PredictionResponse, disease: String, topN: Int = 5): List[FeatureShapValue] = {
    getShapExplanationForDisease(response, disease)
      .map { shapExp =>
        shapExp.features
          .filter(_.value.isDefined)  // Only include non-missing features
          .sortBy(f => -Math.abs(f.shap_value))
          .take(topN)
      }
      .getOrElse(List.empty)
  }

  /**
   * Get features that increase risk for a disease (positive SHAP values)
   */
  def getRiskIncreasingFeatures(response: PredictionResponse, disease: String, topN: Int = 5): List[FeatureShapValue] = {
    getShapExplanationForDisease(response, disease)
      .map { shapExp =>
        shapExp.features
          .filter(f => f.value.isDefined && f.shap_value > 0)
          .sortBy(-_.shap_value)
          .take(topN)
      }
      .getOrElse(List.empty)
  }

  /**
   * Get features that decrease risk for a disease (negative SHAP values)
   */
  def getRiskDecreasingFeatures(response: PredictionResponse, disease: String, topN: Int = 5): List[FeatureShapValue] = {
    getShapExplanationForDisease(response, disease)
      .map { shapExp =>
        shapExp.features
          .filter(f => f.value.isDefined && f.shap_value < 0)
          .sortBy(_.shap_value)  // Sort ascending (most negative first)
          .take(topN)
      }
      .getOrElse(List.empty)
  }

  /**
   * Get overall most influential features across all diseases
   */
  def getMostInfluentialFeaturesOverall(response: PredictionResponse, topN: Int = 10): List[(String, Double)] = {
    response.local_shap match {
      case Some(shapExps) =>
        // Aggregate SHAP values across all diseases
        val featureImpacts = scala.collection.mutable.Map[String, Double]()

        shapExps.foreach { shapExp =>
          shapExp.features
            .filter(_.value.isDefined)
            .foreach { feat =>
              val currentImpact = featureImpacts.getOrElse(feat.name, 0.0)
              featureImpacts(feat.name) = currentImpact + Math.abs(feat.shap_value)
            }
        }

        // Sort by total impact and return top N
        featureImpacts.toList
          .sortBy(-_._2)
          .take(topN)

      case None => List.empty
    }
  }

  /**
   * Generate a risk summary with categorization
   */
  def getRiskSummary(response: PredictionResponse): Map[String, Any] = {
    val highRisk = getHighRiskDiseases(response)
    val mediumRisk = getMediumRiskDiseases(response)
    val lowRisk = getLowRiskDiseases(response)

    Map(
      "overall_risk_score" -> 0,
      "overall_risk_percentage" -> 0,
      "high_risk_count" -> highRisk.length,
      "high_risk_diseases" -> highRisk.map(_.disease),
      "medium_risk_count" -> mediumRisk.length,
      "medium_risk_diseases" -> mediumRisk.map(_.disease),
      "low_risk_count" -> lowRisk.length,
      "patient_id" -> response.patient_id,
      "total_diseases_analyzed" -> response.predictions.length
    )
  }

  /**
   * Check ML service health
   */
  def checkHealth(mlServiceUrl: String = CdsConfig.mlServiceUrl)
                 (implicit system: ActorSystem, ec: ExecutionContext): Boolean = {
    val httpRequest = HttpRequest(
      method = HttpMethods.GET,
      uri = s"$mlServiceUrl/health"
    )

    try {
      val responseFuture: Future[HttpResponse] = Http().singleRequest(httpRequest)
      val response = Await.result(responseFuture, 5.seconds)

      response.status match {
        case StatusCodes.OK =>
          val bodyFuture = Unmarshal(response.entity).to[String]
          val body = Await.result(bodyFuture, 5.seconds)
          println(s"[ML Model] Health check: $body")
          true
        case _ =>
          println(s"[ML Model] Health check failed with status: ${response.status}")
          false
      }
    } catch {
      case ex: Exception =>
        println(s"[ML Model] Health check exception: ${ex.getMessage}")
        false
    }
  }

  /**
   * All diseases the STAGE model predicts: the ML service's list, or the built-in list of [[StageDiseases]] if the
   * service cannot be reached (the prediction request then fails anyway, with the error card)
   */
  def defaultDiseases(mlServiceUrl: String = CdsConfig.mlServiceUrl)
                     (implicit system: ActorSystem, ec: ExecutionContext): Seq[String] =
    getDiseases(mlServiceUrl).filter(_.nonEmpty).getOrElse(StageDiseases.Known.map(_.name))

  /**
   * Get list of all diseases the model can predict (shap-client GET /models/stage/diseases)
   */
  def getDiseases(mlServiceUrl: String = CdsConfig.mlServiceUrl)
                 (implicit system: ActorSystem, ec: ExecutionContext): Option[List[String]] = {
    val httpRequest = HttpRequest(
      method = HttpMethods.GET,
      uri = s"$mlServiceUrl/models/$StageModel/diseases"
    )

    try {
      val responseFuture: Future[HttpResponse] = Http().singleRequest(httpRequest)
      val response = Await.result(responseFuture, 5.seconds)

      response.status match {
        case StatusCodes.OK =>
          val bodyFuture = Unmarshal(response.entity).to[String]
          val body = Await.result(bodyFuture, 5.seconds)
          val json = parse(body)
          val diseases = (json \ "diseases").extract[List[String]]
          println(s"[ML Model] Available diseases (${diseases.length}): ${diseases.mkString(", ")}")
          Some(diseases)
        case _ =>
          println(s"[ML Model] Failed to get diseases: ${response.status}")
          None
      }
    } catch {
      case ex: Exception =>
        println(s"[ML Model] Exception getting diseases: ${ex.getMessage}")
        None
    }
  }

  /**
   * An input of the STAGE model (shap-client GET /models/stage/inputs): the range the model was trained on (values
   * outside are clipped to it), the categories it knows, and the diseases whose model uses it
   */
  case class ModelInput(
                         name: String,
                         `type`: String,
                         min: Option[Double] = None,
                         max: Option[Double] = None,
                         allowed_values: Option[List[String]] = None,
                         unit: Option[String] = None,
                         category: Option[String] = None,
                         diseases: List[String] = Nil,
                         required_by: List[String] = Nil,
                         suggested_by: List[String] = Nil
                       )

  case class ModelInputs(stratum: Option[String], range_source: Option[String], inputs: List[ModelInput])

  /**
   * The STAGE model's inputs for the patient's stratum (sex 'male'/'female' and age in years), or for all strata when
   * they are not known
   */
  def getInputs(sex: Option[String], age: Option[Double], mlServiceUrl: String = CdsConfig.mlServiceUrl)
               (implicit system: ActorSystem, ec: ExecutionContext): Option[ModelInputs] = {
    val query = (sex, age) match {
      case (Some(s), Some(a)) => Uri.Query("sex" -> s, "age" -> a.toString)
      case _ => Uri.Query.Empty
    }
    val httpRequest = HttpRequest(
      method = HttpMethods.GET,
      uri = Uri(s"$mlServiceUrl/models/$StageModel/inputs").withQuery(query)
    )
    try {
      val response = Await.result(Http().singleRequest(httpRequest), 10.seconds)
      val body = Await.result(Unmarshal(response.entity).to[String], 10.seconds)
      response.status match {
        case StatusCodes.OK =>
          val json = parse(body)

          require(
            (json \ "inputs") match {
              case org.json4s.JsonAST.JArray(items) =>
                items.nonEmpty && items.forall(input =>
                  (input \ "required_by").isInstanceOf[org.json4s.JsonAST.JArray] &&
                  (input \ "suggested_by").isInstanceOf[org.json4s.JsonAST.JArray]
                )
              case _ => false
            },
            "ML service response does not contain input priorities"
          )

          val inputs = json.extract[ModelInputs]
          println(s"[ML Model] Model inputs (${inputs.inputs.length}) for stratum ${inputs.stratum.getOrElse("all")}")
          Some(inputs)
        case status =>
          println(s"[ML Model] Failed to get model inputs (${status.intValue()}): $body")
          None
      }
    } catch {
      case ex: Exception =>
        println(s"[ML Model] Exception getting model inputs: ${ex.getMessage}")
        None
    }
  }

  /**
   * Convert a single DiseasePrediction to a simple Map (for easy serialization)
   */
  def predictionToMap(prediction: DiseasePrediction): Map[String, Any] = {
    Map(
      "disease" -> prediction.disease,
      "risk_score" -> prediction.risk_score,
      "risk_percentage" -> (prediction.risk_score * 100).formatted("%.2f")
    )
  }

  /**
   * Convert SHAP explanation to a simple Map (for easy serialization)
   */
  def shapExplanationToMap(shapExp: DiseaseShapExplanation, topN: Int = 10): Map[String, Any] = {
    val topFeatures = shapExp.features
      .filter(_.value.isDefined)
      .sortBy(f => -Math.abs(f.shap_value))
      .take(topN)
      .map { feat =>
        Map(
          "name" -> feat.name,
          "value" -> feat.value.get,
          "shap_value" -> feat.shap_value,
          "impact" -> (if (feat.shap_value > 0) "increases_risk" else "decreases_risk")
        )
      }

    Map(
      "disease" -> shapExp.disease,
      "base_value" -> shapExp.base_value,
      "top_features" -> topFeatures
    )
  }

  /**
   * Print a formatted risk report to console
   */
  def printRiskReport(response: PredictionResponse): Unit = {
    println("\n" + "="*60)
    println(s"Risk Assessment Report for Patient: ${response.patient_id}")
    println("="*60)

    val summary = getRiskSummary(response)
    println(s"\nOverall Risk Score: ${summary("overall_risk_percentage")}%")
    println(s"Total Diseases Analyzed: ${summary("total_diseases_analyzed")}")

    // High risk diseases
    if (summary("high_risk_count").asInstanceOf[Int] > 0) {
      println(s"\n⚠️  HIGH RISK Diseases (${summary("high_risk_count")}):")
      getHighRiskDiseases(response).foreach { pred =>
        println(f"   • ${pred.disease}%-40s ${pred.risk_score * 100}%.2f%%")
      }
    }

    // Medium risk diseases
    if (summary("medium_risk_count").asInstanceOf[Int] > 0) {
      println(s"\n⚡ MEDIUM RISK Diseases (${summary("medium_risk_count")}):")
      getMediumRiskDiseases(response).foreach { pred =>
        println(f"   • ${pred.disease}%-40s ${pred.risk_score * 100}%.2f%%")
      }
    }

    // Most influential features overall
    if (response.local_shap.isDefined) {
      println("\n Most Influential Factors Overall:")
      getMostInfluentialFeaturesOverall(response, 5).foreach { case (feature, impact) =>
        println(f"   • ${feature}%-40s Impact: ${impact}%.4f")
      }
    }

    println("\n" + "="*60 + "\n")
  }
}
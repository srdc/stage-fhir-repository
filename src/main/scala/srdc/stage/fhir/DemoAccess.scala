package srdc.stage.fhir

import io.onfhir.api.{FHIR_HTTP_OPTIONS, FHIR_INTERACTIONS, Resource}
import io.onfhir.api.model.FHIRRequest
import io.onfhir.authz.{AuthzConstraints, AuthzContext, AuthzResult}
import io.onfhir.config.FhirConfigurationManager
import org.json4s._
import srdc.stage.fhir.config.StageConfig

import scala.jdk.CollectionConverters._
import scala.util.Try

/**
 * Access of the public demonstrator account (the "demo practitioner" of smart-apps/demonstrator, whose credentials are
 * shown on its sign-in page): full access to the demonstrator's patient copies and their data, read-only access to the
 * shared definitions the apps need, nothing else.
 *
 * A token is a demo token when it has a scope starting with `stage.demo-access.scope-prefix` ("demo/": the scope
 * "demo/ *.*" without the space, granted by onAuth to the role demo-practitioner). Its other scopes are ignored: a demo token never gets more than
 * this, even if it also carries user/ or patient/ scopes. A demo user without the demo scope in the token (e.g. an app
 * that does not request it) has no FHIR scopes at all, so it fails closed.
 *
 * What is demo data:
 *  - a Patient whose id starts with `patient-id-prefix` ("demo-"; the demonstrator copies are demo-<session>-sb-pN);
 *    new demo patients must also carry the demonstrator tag (so that the daily cleanup finds them);
 *  - a resource of another type of the Patient compartment whose Patient references all point to demo patients and
 *    that has at least one of them or the demonstrator tag (`tag-system`|`tag-code`). This covers what the apps
 *    save for the copy (QuestionnaireResponse, RiskAssessment, CarePlan, Goal, Observation, ...), which is not tagged.
 *
 * Rules:
 *  - patient data: read, search, create, update, delete and instance operations on demo data; the stored version and
 *    the new content are both checked, so a resource can neither be taken from nor moved to a real patient. Searches
 *    on a demo patient (patient/subject parameter, or Patient/{id}/X compartment search) are allowed as they are;
 *    other searches are narrowed to the tagged resources (_tag). Patch and conditional update/delete are refused
 *    (onFHIR cannot check their outcome beforehand), and so are type-level operations.
 *  - `shared-read-types` (definitions, terminology, practitioners): read, search, history and the terminology
 *    operations of `shared-operations`; no writes.
 *  - transaction and batch: allowed, onFHIR authorizes each entry with these rules.
 *  - anything else (other types, Binary, system-level search and history, system operations): refused.
 *
 * Not covered: `_include` follows the references of the returned demo resources, so a visitor who writes a reference
 * to the id of a non-demo resource into demo data can read that resource back. The ids are not listable with the
 * demo account; the repository holds synthetic test data only.
 */
object DemoAccess {

  private val config = Try(StageConfig.config.getConfig("stage.demo-access")).toOption

  private def string(key: String, default: String): String =
    config.flatMap(c => Try(c.getString(key)).toOption).getOrElse(default)

  private def strings(key: String, default: Set[String]): Set[String] =
    config.flatMap(c => Try(c.getStringList(key).asScala.toSet).toOption).getOrElse(default)

  /** Scopes that make a token a demo token */
  val scopePrefix: String = string("scope-prefix", "demo/")
  /** Tag of the demonstrator's patient copies */
  val tagSystem: String = string("tag-system", "http://stage-healthyaging.eu/fhir/CodeSystem/demonstrator")
  val tagCode: String = string("tag-code", "demo-copy")
  /** Id prefix of the demo patients */
  val patientIdPrefix: String = string("patient-id-prefix", "demo-")
  /** Types a demo token may read but not change */
  val sharedReadTypes: Set[String] = strings("shared-read-types", Set(
    "Questionnaire", "ValueSet", "CodeSystem", "ConceptMap", "NamingSystem", "StructureDefinition", "SearchParameter",
    "OperationDefinition", "CompartmentDefinition", "CapabilityStatement", "PlanDefinition", "ActivityDefinition",
    "Library", "Measure", "Organization", "Practitioner", "PractitionerRole", "Location", "HealthcareService",
    "Medication"))
  /** Operations a demo token may call on the shared types */
  val sharedOperations: Set[String] = strings("shared-operations", Set("$expand", "$validate-code", "$lookup", "$translate", "$subsumes"))

  private val readInteractions = Set(FHIR_INTERACTIONS.READ, FHIR_INTERACTIONS.VREAD, FHIR_INTERACTIONS.SEARCH,
    FHIR_INTERACTIONS.HISTORY_INSTANCE, FHIR_INTERACTIONS.HISTORY_TYPE)

  /** Search parameters that put a search on one patient */
  private val patientSearchParams = Set("patient", "subject")

  /** If the token is a demo token */
  def isDemoToken(authzContext: AuthzContext): Boolean = authzContext.scopes.exists(_.startsWith(scopePrefix))

  /** Authorization decision for a demo token */
  def authorize(fhirRequest: FHIRRequest): AuthzResult =
    fhirRequest.resourceType match {
      case None =>
        fhirRequest.interaction match {
          // each entry is authorized with these rules by onFHIR
          case FHIR_INTERACTIONS.TRANSACTION | FHIR_INTERACTIONS.BATCH => AuthzResult.success()
          case other => refuse(s"The demonstrator account cannot use the system-level interaction '$other'")
        }
      case Some(rtype) if sharedReadTypes.contains(rtype) =>
        if (readInteractions.contains(fhirRequest.interaction) || sharedOperations.contains(fhirRequest.interaction))
          AuthzResult.success()
        else
          refuse(s"The demonstrator account can only read $rtype")
      case Some(rtype) if rtype == "Patient" || inPatientCompartment(rtype) => authorizePatientData(rtype, fhirRequest)
      case Some(rtype) => refuse(s"The demonstrator account has no access to $rtype")
    }

  private def authorizePatientData(rtype: String, fhirRequest: FHIRRequest): AuthzResult = {
    val interaction = fhirRequest.interaction
    interaction match {
      case FHIR_INTERACTIONS.SEARCH | FHIR_INTERACTIONS.HISTORY_TYPE if fhirRequest.resourceId.isEmpty =>
        if (fhirRequest.compartmentType.isDefined)
          if (fhirRequest.compartmentType.contains("Patient") && fhirRequest.compartmentId.exists(isDemoPatientId))
            AuthzResult.success()
          else
            refuse("The demonstrator account can only search the compartments of its demo patients")
        else if (rtype != "Patient" && searchesDemoPatient(fhirRequest))
          AuthzResult.success()
        else
          tagFilter(rtype)

      case FHIR_INTERACTIONS.CREATE =>
        if (fhirRequest.resource.exists(r => isDemoContent(rtype, r, None))) AuthzResult.success()
        else refuse("The demonstrator account can only create data of its demo patients")

      case FHIR_INTERACTIONS.PATCH =>
        refuse("The demonstrator account cannot patch resources, use update")

      case _ if fhirRequest.resourceId.isEmpty =>
        refuse(s"The demonstrator account cannot use '$interaction' on $rtype without a resource id")

      // instance level: read, vread, history, update, delete, operations
      case _ =>
        val storedOk = fhirRequest.getResolvedTargetResource.forall(r => isDemoResource(rtype, r))
        val givenOk = interaction match {
          case FHIR_INTERACTIONS.UPDATE => fhirRequest.resource.exists(r => isDemoContent(rtype, r, fhirRequest.resourceId))
          case _ => true
        }
        if (storedOk && givenOk) AuthzResult.success()
        else refuse(s"The demonstrator account can only access the data of its demo patients")
    }
  }

  /** Stored resource: demo data? */
  private def isDemoResource(rtype: String, resource: Resource): Boolean =
    if (rtype == "Patient") id(resource).exists(isDemoPatientId)
    else {
      val patients = patientReferences(resource)
      patients.forall(isDemoPatientId) && (patients.nonEmpty || isTagged(resource))
    }

  /** New content (create, update): demo data, and a new Patient has the demo id and the tag */
  private def isDemoContent(rtype: String, resource: Resource, requestId: Option[String]): Boolean =
    if (rtype == "Patient") requestId.orElse(id(resource)).exists(isDemoPatientId) && isTagged(resource)
    else isDemoResource(rtype, resource)

  private def isDemoPatientId(id: String): Boolean = id.startsWith(patientIdPrefix)

  private def inPatientCompartment(rtype: String): Boolean =
    FhirConfigurationManager.fhirConfig.compartmentRelations.get("Patient").exists(_.isDefinedAt(rtype))

  private def id(resource: Resource): Option[String] = (resource \ "id") match {
    case JString(s) => Some(s)
    case _ => None
  }

  private def isTagged(resource: Resource): Boolean =
    (resource \ "meta" \ "tag") match {
      case JArray(tags) => tags.exists(t => (t \ "system") == JString(tagSystem) && (t \ "code") == JString(tagCode))
      case _ => false
    }

  private val PatientReference = """(?:^|.*/)Patient/([^/?#]+)(?:/_history/[^/?#]+)?$""".r

  /** Ids of the Patients referenced anywhere in the resource (literal references; contained resources included) */
  private def patientReferences(resource: Resource): Seq[String] =
    resource.filterField {
      case ("reference", JString(_)) => true
      case _ => false
    }.collect { case (_, JString(PatientReference(pid))) => pid }

  /** If the search is restricted to demo patients: a patient/subject parameter whose values are all demo patients */
  private def searchesDemoPatient(fhirRequest: FHIRRequest): Boolean =
    fhirRequest.queryParams.exists { case (key, values) =>
      val (name, modifier) = key.span(_ != ':')
      patientSearchParams.contains(name) && (modifier.isEmpty || modifier == ":Patient") &&
        values.exists(value => value.split(',').forall(v => patientIdOfSearchValue(v).exists(isDemoPatientId)))
    }

  private def patientIdOfSearchValue(value: String): Option[String] = value.trim match {
    case PatientReference(pid) => Some(pid)
    case plain if plain.nonEmpty && !plain.contains('/') => Some(plain)
    case _ => None
  }

  /** Narrow the search to the tagged resources */
  private def tagFilter(rtype: String): AuthzResult =
    AuthzResult.filtering(AuthzConstraints(Seq(
      FhirConfigurationManager.fhirSearchParameterValueParser.parseSearchParameters(
        rtype, Map("_tag" -> List(s"$tagSystem|$tagCode")), Some(FHIR_HTTP_OPTIONS.FHIR_SEARCH_LENIENT))
    ), Nil))

  private def refuse(reason: String): AuthzResult = AuthzResult.failureInsufficientScope(reason)
}

// Permanently delete all data of one or more patients from an onFHIR MongoDB database,
// including the version history (<Type>_history collections) that a FHIR DELETE keeps.
//
// Runs in the mongo shell (mongo 4.4 or mongosh), no other dependencies. DRY RUN by default.
//
//   # dry run: counts per collection, deletes nothing
//   mongo <db> --quiet --eval 'var pids=["<patient id>"]' purge-patient-data.js
//   # delete, but keep the Patient resource itself (references from new data keep working)
//   mongo <db> --quiet --eval 'var pids=["<id1>","<id2>"]; var keepPatient=true; var confirm=true' purge-patient-data.js
//   # in docker: docker cp purge-patient-data.js <mongo container>:/tmp/ && docker exec <mongo container> mongo <db> --quiet --eval '...' /tmp/purge-patient-data.js
//
// Options (set with --eval before the script):
//   pids         patient ids (required)
//   confirm      true = delete; otherwise dry run
//   keepPatient  true = keep the Patient resource (and its history), delete only the data referencing it
//   types        restrict to these resource types, e.g. ["Observation","QuestionnaireResponse"]
//   includeAudit true = also delete AuditEvent/Provenance records about the patient (kept by default: they log who did what)
//
// A resource is the patient's data if one of REF_PATHS references Patient/<id> (onFHIR stores a reference
// "Patient/x" as {__rtype:"Patient", __rid:"x"}). Take a backup first (mongodump), and remove the patient's
// onAuth account separately if they also have one.

var REF_PATHS = ["subject", "patient", "for", "beneficiary", "individual", "author", "source", "performer",
                 "informationSource", "recorder", "asserter", "requester", "participant.actor", "participant.member",
                 "link.target", "link.other", "agent.who", "entity.what", "context.patient"];

if (typeof pids === "undefined" || !Array.isArray(pids) || pids.length === 0) {
  print("Set the patient ids: --eval 'var pids=[\"<id>\"]'");
  quit(1);
}
var doDelete = (typeof confirm !== "undefined" && confirm === true);
var keep = (typeof keepPatient !== "undefined" && keepPatient === true);
var onlyTypes = (typeof types !== "undefined" && Array.isArray(types)) ? types : null;
var audit = (typeof includeAudit !== "undefined" && includeAudit === true);
var AUDIT_TYPES = ["AuditEvent", "Provenance"];

var refFilter = {$or: REF_PATHS.map(function (p) {
  var f = {};
  f[p + ".reference.__rtype"] = "Patient";
  f[p + ".reference.__rid"] = {$in: pids};
  return f;
})};

print((doDelete ? "DELETING" : "DRY RUN (add confirm=true to delete)") + " - database " + db.getName() +
      ", patients " + pids.join(", ") + (keep ? ", keeping the Patient resources" : ""));

var total = 0;
db.getCollectionNames().sort().forEach(function (name) {
  if (name.indexOf("system.") === 0) return;
  var rtype = name.replace(/_history$/, "");
  if (!/^[A-Z][A-Za-z]+$/.test(rtype)) return;          // FHIR resource collections only
  if (onlyTypes && onlyTypes.indexOf(rtype) < 0) return;
  if (!audit && AUDIT_TYPES.indexOf(rtype) >= 0) return;

  var filter = refFilter;
  if (rtype === "Patient") {
    // only the patient itself; other patients that link to it stay
    if (keep) return;
    filter = {id: {$in: pids}};
  }
  var n = db.getCollection(name).countDocuments(filter);
  if (n === 0) return;
  total += n;
  if (doDelete) {
    var r = db.getCollection(name).deleteMany(filter);
    print("  " + name + ": deleted " + r.deletedCount);
  } else {
    print("  " + name + ": " + n);
  }
});
print((doDelete ? "Deleted " : "Would delete ") + total + " documents (current versions + history).");

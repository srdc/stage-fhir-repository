"""
Assembles the folder that is copied to stage.srdc.com.tr (default: <workspace>/Distribution/stage-srdc) from this
folder and the checkouts of the workspace (README.md of the repository, "Related repositories"):

  compose files, scripts, README, nginx locations   this folder (deploy/kroniq)
  shared-infra/postgres/databases.sh                 deploy/testing/postgres
  fhir/fhir-conf, fhir/cds-conf,                     this repository, with its gitignored secrets (signing keys,
  fhir/application-docker.conf                       secrets.conf, protected-resource-server-metadata.json)
  onauth/conf                                        stage-onauth: conf/application-matrix.conf as application.conf, realm
                                                     smart (+ client stage-services for onfhir-feast)
  ml/onfhir-feast                                    onfhir-feast: jar (mvn package first) and definitions; its
                                                     application.conf with the data source of the repository
  secrets/                                           generated once: PostgreSQL passwords, secrets of the onAuth
                                                     clients stage-services and stage-data-loader

The sources still name the endpoints of kroniq (https://kroniq.srdc.com.tr/stage-onauth, .../smart-apps): they are
rewritten to PUBLIC_HOST of .env with the paths of this deployment (/onauth; the apps at /<app>, the dashboard at /). The canonical URLs of the
conformance resources and codes (http://kroniq.srdc.com.tr/fhir/...) are identifiers and stay as they are.

  python package.py [target]          (environment: STAGE_ONAUTH_DIR, ONFHIR_FEAST_DIR for checkouts elsewhere)

Run it again after changing any of these; it replaces what it writes and keeps .env, secrets/ and everything else of
the target (e.g. fdp/). The target holds secrets: it is not a git folder and must not become one.
"""
import json
import os
import pathlib
import re
import secrets
import shutil
import sys
import urllib.parse

HERE = pathlib.Path(__file__).resolve().parent
REPO = HERE.parents[1]
WORKSPACE = REPO.parent
TARGET = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else WORKSPACE / 'Distribution' / 'stage-srdc').resolve()
ONAUTH = pathlib.Path(os.environ.get('STAGE_ONAUTH_DIR', WORKSPACE / 'stage-onauth')).resolve()
FEAST = pathlib.Path(os.environ.get('ONFHIR_FEAST_DIR', WORKSPACE / 'onfhir-feast')).resolve()

LAYOUT = ['README.md', 'nginx-locations.conf', 'deploy.sh', 'deploy-all.sh', 'destroy.sh', 'destroy-all.sh',
          'shared-infra/docker-compose.yml', 'fhir/docker-compose.yml',
          'onauth/docker-compose.yml', 'apps/docker-compose.yml', 'ml/docker-compose.yml']
REPO_SECRETS = ['fhir-conf/jwks.json', 'fhir-conf/secrets.conf',
                'fhir-conf/protected-resource-server-metadata.json']


def text_lf(src: pathlib.Path, dst: pathlib.Path):
    """copies a text file with LF line ends (the server is Linux)"""
    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_bytes(src.read_bytes().replace(b'\r\n', b'\n'))
    if dst.suffix == '.sh':
        dst.chmod(0o755)


def tree(src: pathlib.Path, dst: pathlib.Path):
    if dst.exists():
        shutil.rmtree(dst)
    shutil.copytree(src, dst)


def secret(name: str) -> str:
    p = TARGET / 'secrets' / name
    if not p.exists():
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(secrets.token_urlsafe(24), encoding='utf-8')
        print('  generated secrets/' + name)
    return p.read_text(encoding='utf-8').strip()


def write_json(p: pathlib.Path, content):
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(json.dumps(content, indent=2) + '\n', encoding='utf-8')


def env_value(name: str) -> str:
    for line in (TARGET / '.env').read_text(encoding='utf-8').splitlines():
        if line.startswith(name + '='):
            return line.split('=', 1)[1].strip()
    sys.exit(f'{name} missing in {TARGET / ".env"}')


# endpoints of kroniq in the sources -> this deployment (the canonical URLs, http://kroniq.srdc.com.tr/fhir/..., stay)
KRONIQ_ENDPOINTS = re.compile(rb'https://kroniq\.srdc\.com\.tr/(stage-onauth|stage-fhir|stage-shl|smart-apps/dashboard|smart-apps)\b')


def rewrite_endpoints(paths, public_host: str):
    paths_of = {b'stage-onauth': b'/onauth', b'stage-fhir': b'/fhir', b'stage-shl': b'',
                # the apps directly under the host, the dashboard at the host itself
                b'smart-apps/dashboard': b'', b'smart-apps': b''}
    for p in paths:
        content = p.read_bytes()
        new = KRONIQ_ENDPOINTS.sub(lambda m: public_host.encode() + paths_of[m.group(1)], content)
        if new != content:
            p.write_bytes(new)
            print('  endpoints rewritten:', p.relative_to(TARGET).as_posix())


missing = [s for s in REPO_SECRETS if not (REPO / s).exists()]
if missing:
    sys.exit(f'missing in {REPO}: {missing} (gitignored secrets, see the README of the repository)')
if not (ONAUTH / 'conf/realms/smart/realm.json').exists():
    sys.exit(f'no stage-onauth checkout at {ONAUTH} (STAGE_ONAUTH_DIR)')

print('target:', TARGET)
TARGET.mkdir(parents=True, exist_ok=True)

# layout
for name in LAYOUT:
    text_lf(HERE / name, TARGET / name)
if not (TARGET / '.env').exists():
    text_lf(HERE / '.env', TARGET / '.env')
elif (TARGET / '.env').read_bytes().replace(b'\r\n', b'\n') != (HERE / '.env').read_bytes().replace(b'\r\n', b'\n'):
    print('  note: .env of the target differs from deploy/stage-srdc/.env and was kept')
text_lf(REPO / 'deploy/testing/postgres/databases.sh', TARGET / 'shared-infra/postgres/databases.sh')
public_host = env_value('PUBLIC_HOST')
onauth_path = '/onauth'

# secrets of the stack
secret('postgres.secret')
feast_db_password = secret('postgres-onfhir_feast.secret')
services_secret = secret('stage-services.secret')

# repository
tree(REPO / 'fhir-conf', TARGET / 'fhir/fhir-conf')
tree(REPO / 'cds-conf', TARGET / 'fhir/cds-conf')
text_lf(REPO / 'application-docker.conf', TARGET / 'fhir/application-docker.conf')
rewrite_endpoints([TARGET / 'fhir/application-docker.conf', *(TARGET / 'fhir/fhir-conf').glob('*.json')], public_host)
print('  fhir: fhir-conf, cds-conf, application-docker.conf')

# onAuth
text_lf(ONAUTH / 'conf/application-matrix.conf', TARGET / 'onauth/conf/application.conf')
realm = TARGET / 'onauth/conf/realms/smart'
tree(ONAUTH / 'conf/realms/smart', realm)
# redirect URIs of the apps (clients/smart-test.json) and the comments of application.conf
rewrite_endpoints([TARGET / 'onauth/conf/application.conf', *realm.rglob('*.json')], public_host)
# the public address onAuth builds its redirects with (after login, back to the authorize request): reverse-proxy block
onauth_conf = TARGET / 'onauth/conf/application.conf'
public = urllib.parse.urlsplit(public_host)
conf_text, n = re.subn(r'(reverse-proxy\s*\{[^}]*?protocol\s*=\s*)"[^"]*"(\s*host\s*=\s*)"[^"]*"(\s*base-uri\s*=\s*)"[^"]*"',
                       lambda m: f'{m.group(1)}"{public.scheme}"{m.group(2)}"{public.netloc}"{m.group(3)}"{onauth_path.strip("/")}/api"',
                       onauth_conf.read_text(encoding='utf-8'))
if n != 1:
    sys.exit(f'reverse-proxy block (protocol, host, base-uri) not found in {onauth_conf}')
onauth_conf.write_text(conf_text, encoding='utf-8', newline='\n')
# callbacks of all the apps of the smart-apps image (its docker/default.conf.template): /<app>/, the dashboard at /
smart_test = json.loads((realm / 'clients/smart-test.json').read_text(encoding='utf-8'))
smart_test['redirect_uris'] = list(dict.fromkeys(smart_test['redirect_uris'] + [public_host + '/callback'] + [
    f'{public_host}/{app}/callback' for app in ('qrisk', 'qrisk3', 'score2', 'advance', 'acc_aha', 'risk-prediction',
                                                'shc-generator', 'demonstrator')]))
write_json(realm / 'clients/smart-test.json', smart_test)
# SMART context resolution (patient selection at launch) reads the patients from the STAGE repository on stage-network
repo_client = json.loads((realm / 'clients/fhir-repo.json').read_text(encoding='utf-8'))
if 'smart_context_resolution' in repo_client:
    repo_client['smart_context_resolution']['fhirServerBaseUrl'] = 'http://stage-fhir:8080/fhir'
    write_json(realm / 'clients/fhir-repo.json', repo_client)
# client stage-services (client credentials, read access to all data): onfhir-feast reads the repository with it
base = json.loads((realm / 'clients/smart-test.json').read_text(encoding='utf-8'))
client = {k: v for k, v in base.items() if k not in ('redirect_uris', 'registration_access_token')}
client.update({
    'client_id': 'stage-services', 'client_name': 'STAGE services (onfhir-feast)', 'client_secret': services_secret,
    'token_endpoint_auth_method': 'client_secret_basic', 'scope': 'user/*.read', 'grant_types': ['client_credentials'],
    'response_types': ['code'], 'access_type': 'bearer-only', 'contacts': []})
write_json(realm / 'clients/stage-services.json', client)
write_json(realm / 'policies/stage-services-policy.json', {
    'id': 'stage-services-policy', 'rs_id': 'fhir-repo', 'logic': 'positive', 'policy_type': 'client',
    'client_id': 'stage-services'})
write_json(realm / 'rules/stage-services-can-read-all-data.json', {
    'id': 'stage-services-can-read-all-data', 'description': 'STAGE services (onfhir-feast) can read all data',
    'client_id': 'fhir-repo', 'scopes': ['user/*.read'], 'policies': ['stage-services-policy'], 'strategy': 'unanimous'})
# client stage-data-loader (client credentials, read and write access to all data): loading test data and copying data
# from another deployment, run by the operators from their machine with secrets/stage-data-loader.secret. To switch it
# off: is_authorization_active false in onauth-manager
client = dict(client, client_id='stage-data-loader', client_name='STAGE data loading (operators)',
              client_secret=secret('stage-data-loader.secret'), scope='user/*.*')
write_json(realm / 'clients/stage-data-loader.json', client)
write_json(realm / 'policies/stage-data-loader-policy.json', {
    'id': 'stage-data-loader-policy', 'rs_id': 'fhir-repo', 'logic': 'positive', 'policy_type': 'client',
    'client_id': 'stage-data-loader'})
write_json(realm / 'rules/stage-data-loader-can-access-all-data.json', {
    'id': 'stage-data-loader-can-access-all-data', 'description': 'STAGE data loading (operators) can read and write all data',
    'client_id': 'fhir-repo', 'scopes': ['user/*.*'], 'policies': ['stage-data-loader-policy'], 'strategy': 'unanimous'})
print('  onauth: application.conf, realm smart (+ stage-services, stage-data-loader)')

# onfhir-feast
feast = TARGET / 'ml/onfhir-feast'
feast.mkdir(parents=True, exist_ok=True)
jar = FEAST / 'onfhir-feast-server/target/onfhir-feast-standalone.jar'
if jar.exists():
    shutil.copy2(jar, feast / jar.name)
    tree(FEAST / 'definitions', feast / 'definitions')
    print('  ml: onfhir-feast jar and definitions from', FEAST)
else:
    print(f'  note: no onfhir-feast jar at {jar} (mvn package in the checkout; ONFHIR_FEAST_DIR): ml/onfhir-feast incomplete')
source = '''  %s {
    id = "%s"
    interface = "fhir"
    sourceType = "fhir-api"
    version = "R4B"
    baseUrl = "%s"
    numRecordsPerPage = 500
    numRecordsPerBatch = 10000
    numEntityPerQuery = 250
    numOfPartitions = 4
    requestTimeout = "300 seconds"
    paginationParam = "_page"
    auth {
      type = "client-credentials"
      tokenEndpoint = "http://stage-onauth%s/api/smart/token"
      clientId = "stage-services"
      clientSecret = "%s"
      scopes = ["user/*.read"]
      aud = "fhir-repo"
    }
  }
'''
(feast / 'application.conf').write_text(
    '# Written by package.py (holds secrets)\n'
    'include classpath("application.conf")\n\n'
    'onfhir-feast.server.root-url = "http://stage-onfhir-feast:8085/onfhir-feast"\n'
    'onfhir-feast.etl.offline-repository.rootDir = "/data/output-data"\n'
    '# jobs, datasets and the akka persistence of onfhir-feast: its database and role in stage-db\n'
    'slick-postgres.db.serverName = "stage-db"\n'
    'slick-postgres.db.databaseName = "onfhir_feast"\n'
    'slick-postgres.db.properties.user = "onfhir_feast"\n'
    'slick-postgres.db.properties.password = "%s"\n' % feast_db_password +
    '# replaces the data sources of the default configuration\n'
    'onfhir-feast.etl.data-sources = null\n'
    'onfhir-feast.etl.data-sources {\n'
    + source % ('stageFhir', 'stageFhir', 'http://stage-fhir:8080/fhir', onauth_path, services_secret)
    + '}\n', encoding='utf-8')

# no endpoint of kroniq may be left in what the server reads
left = [p.relative_to(TARGET).as_posix() for p in TARGET.rglob('*')
        if p.is_file() and p.suffix in ('.json', '.conf', '.yml', '.sh', '.env', '') and p.stat().st_size < 5_000_000
        and (KRONIQ_ENDPOINTS.search(p.read_bytes()) or b'"kroniq.srdc.com.tr"' in p.read_bytes())]
if left:
    sys.exit(f'endpoints of kroniq left in: {left}')
print('done')

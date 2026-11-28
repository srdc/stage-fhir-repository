# STAGE stack on https://stage.srdc.com.tr

The deployment of the STAGE services on stage.srdc.com.tr, the successor of kroniq.srdc.com.tr (`deploy/kroniq`,
removed once this one is stable). This folder (in git, no secrets) is the source; `package.py` assembles from it, and
from the checkouts of the workspace, the folder that is copied to the server (`<workspace>/Distribution/stage-srdc`,
holds secrets, not in git).

| Component | Containers | Public path (host nginx, `nginx-locations.conf`) | Host port |
|---|---|---|---|
| `shared-infra` | `stage-mongo`, `stage-redis`, `stage-db` (PostgreSQL), `stage-db-setup` (one-shot) | none | none |
| `fhir` | `stage-fhir`: FHIR, CDS Hooks (`/fhir/cds-hooks`), SMART Health Links (`/shl`) | `/fhir`, `/shl` | 7702 |
| `onauth` | `stage-onauth` (realm `smart`) | `/onauth` | 7709 |
| `apps` | `stage-smart-apps`: the dashboard at `/`, the apps at `/<app>/` (`/risk-prediction/`, `/qrisk3/`, ...) | `/` (and `/smart-apps/...` redirected) | 7700 |
| `ml` | `stage-shap-client`, `stage-fhir-rag-med`, `stage-onfhir-feast` | none (the repository calls them) | none |

All containers are on the external network `stage-network`; host ports listen on 127.0.0.1 only. Deployed separately:
the FAIR Data Point (`/fdp`) and the PPI clinician study (`/study`, port 7720, smart-apps branch `ppi-study`,
`docker/ppi-study`).

### Paths and URLs

Compared with kroniq the `stage-` prefixes are gone: `/stage-fhir` -> `/fhir`, `/stage-shl/shl` -> `/shl`,
`/stage-onauth` -> `/onauth`, `/smart-apps/dashboard/` -> `/`, `/smart-apps/<app>/` -> `/<app>/`. The sources (fhir-conf, the onAuth realm) still name the kroniq endpoints; `package.py`
rewrites them to `PUBLIC_HOST` of `.env` and stops if one is left. The canonical URLs of the conformance resources and
code systems (`http://kroniq.srdc.com.tr/fhir/...`) are identifiers, used in the data and the apps, and stay as they are.

### Shared stores

| Store | Used by |
|---|---|
| `stage-mongo` (MongoDB 4.4) | `onfhir` (STAGE repository), `stage_onauth_smart` (onAuth), `fdp` (FAIR Data Point) |
| `stage-redis` (Redis 7, AOF) | database 0: onAuth (flushed when its realm is reloaded); 1: fhir-rag-med. Never `FLUSHALL`, no `maxmemory` |
| `stage-db` (PostgreSQL 16) | database and role `onfhir_feast`; the superuser only administers (`shared-infra/postgres/databases.sh`, run by `stage-db-setup` on every deploy) |

## Images

Built on a development machine from the workspace (README of the repository, "Related repositories": pull every
checkout first, smart-apps on `main`), then pushed to nexus:

| Image | Build | Contains |
|---|---|---|
| `nexus.srdc.com.tr:18445/stage/fhir-repository` | `cd stage-fhir-repository && mvn clean package -DskipTests && docker build -t nexus.srdc.com.tr:18445/stage/fhir-repository .` | STAGE repository, CDS services, SMART Health Links (configuration mounted) |
| `nexus.srdc.com.tr:18445/stage/smart-apps` | `cd smart-apps && npm ci && build-docker.bat` (each app built for `/<app>/`, the dashboard for `/`), then `docker tag srdc/smart-apps nexus.srdc.com.tr:18445/stage/smart-apps` | the apps (paths `/fhir`, `/shl`, `/onauth`) |
| `nexus.srdc.com.tr:18445/stage/onauth` | `cd stage-onauth && ./build.sh` (its README: onauth-server and onauth-manager checkouts) | onAuth (configuration mounted) |
| `nexus.srdc.com.tr:18445/stage/shap-client` | `cd shap-client && docker build -t nexus.srdc.com.tr:18445/stage/shap-client .` (its `Dockerfile`) | shap-client code and models (incl. the STAGE model package `data/models/stage_v0_3_1`: only its `metadata.json` is in git, the model ZIP is extracted into it) |
| `nexus.srdc.com.tr:18445/stage/fhir-rag-med` | `cd fhir-rag-med && docker build -t nexus.srdc.com.tr:18445/stage/fhir-rag-med .` | fhir-rag-med |

```
docker push nexus.srdc.com.tr:18445/stage/<image>
```

onfhir-feast has no image: `package.py` copies its jar (`mvn package` in the onfhir-feast checkout) and definitions,
and `stage-onfhir-feast` runs them on `eclipse-temurin:11-jre`.

## Prepare the server folder

```
python deploy/stage-srdc/package.py   # into <workspace>/Distribution/stage-srdc; ONFHIR_FEAST_DIR / STAGE_ONAUTH_DIR for checkouts elsewhere
```

It needs the gitignored secrets of the repository (`fhir-conf/jwks.json`, `secrets.conf`,
`protected-resource-server-metadata.json`) and generates `secrets/` (PostgreSQL passwords, the secret of client
`stage-services`) once. Copy the folder to the server (it keeps `.env` and `secrets/` of an existing copy; the server copy
of `secrets/` must stay, or the PostgreSQL passwords no longer match).

## Deploy

```
./deploy-all.sh                 # shared-infra -> fhir -> onauth -> apps -> ml, each healthy before the next
./deploy.sh fhir                # one component (pulls its images first): shared-infra, fhir, onauth, apps, ml
./destroy.sh apps               # stops a component; volumes are kept. destroy-all.sh: all, in reverse order
```

nginx: the locations of `nginx-locations.conf` in the `server_name stage.srdc.com.tr` block (443), then
`nginx -t && systemctl reload nginx`.

After changing configuration (`package.py` again, copy): `./deploy.sh <component>` recreates what changed; the
repository reads `fhir-conf` on start, so `docker restart stage-fhir` after a change there.

onAuth stores realm `smart` in its database on the first start (so the first deployment loads it from the files). To
load `onauth/conf/realms/smart` again (drops onAuth's database and Redis database 0: everyone is logged out, changes made
only in onauth-manager are lost):

```
ONAUTH_REALM_INIT=true ./deploy.sh onauth
docker logs -f stage-onauth     # until "Rule metadata is stored - /sps/conf/realms/smart"
./deploy.sh onauth              # recreates it with ONAUTH_REALM_INIT=false, or every restart reloads again
```

Realm `smart` is the one of the files: clients `liva` and `abacus` have the secrets of the files (give them to LIVA and
ABACUS with the new URLs), users as in the files (`stage_admin`, `liva_admin`, `abacus_admin`, test patients and
practitioners). `package.py` adds two client-credentials clients: `stage-services` (read access, onfhir-feast) and
`stage-data-loader` (read and write access, for loading test data or copying data in from the operators' machine; its
secret is `secrets/stage-data-loader.secret`; switch it off in onauth-manager when not needed).

## Checks

```
curl -s https://stage.srdc.com.tr/fhir/metadata | head -c 100
curl -s https://stage.srdc.com.tr/fhir/cds-hooks/cds-services | head -c 100
curl -s https://stage.srdc.com.tr/onauth/api/smart/.well-known/openid-configuration | head -c 100
curl -s https://stage.srdc.com.tr/fhir/.well-known/smart-configuration | head -c 200
curl -s https://stage.srdc.com.tr/fhir/.well-known/jwks.json      # public keys only (no "d")
curl -si -X POST https://stage.srdc.com.tr/shl/unknown/m -H "Content-Type: application/json" -d '{"recipient":"test"}' | head -1   # 404
```

Then https://stage.srdc.com.tr/ (the dashboard, login STAGE) and e.g. https://stage.srdc.com.tr/risk-prediction/. The SHL conformance tests
(`deploy/testing/shl-conformance`, `SHL_URL=https://stage.srdc.com.tr`) run against the server too; they create test
links.

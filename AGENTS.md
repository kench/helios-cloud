# AGENTS.md

helios-cloud holds the AWS side of Helios: the CDK stack `HeliosCloud` (TypeScript, in `cdk/`)
and the bootstrap service's Lambdas (Java 25, in `lambda/`). The design is in Notion: "Helios -
Project Status and Handoff", the Bootstrap API page, and LLD 2 (cloud infrastructure). `README.md`
describes each nested stack and how to build and deploy. `cdk/AGENTS.md` has the CDK-specific
instructions (read the construct READMEs first, style, checks).

## What's deployed

`HeliosCloud` in account 857247606239, us-west-2, with nested stacks:

| Stack | File | What |
| --- | --- | --- |
| DeviceIdentity | `cdk/lib/device_identity_stack.ts` | `helios-device-policy`, the device role and `helios-device-role-alias` |
| ScannerAccess | `cdk/lib/scanner_access_stack.ts` | `helios-scanner-policy`, the scanner role (SOBA's check-in tables only) and `helios-scanner-role-alias` |
| Provisioning | `cdk/lib/provisioning_stack.ts` | `helios-provisioning` role and `helios-provisioner` user |
| Operator | `cdk/lib/operator_stack.ts` | `helios-operator` role for device commands |
| Bootstrap | `cdk/lib/bootstrap_stack.ts` | Device, admin and control APIs (one REST API, java25 ARM64 Lambdas, DynamoDB) |
| StreamMetrics | `cdk/lib/stream_metrics_stack.ts` | Stream metrics (LLD 15): IoT rule → SQS → `StreamMetrics` Lambda → DynamoDB, a DLQ alarm |
| LocationHistory | `cdk/lib/location_history_stack.ts` | Location history (LLD 17): IoT rule on `gps` shadow updates → SQS → `LocationHistory` Lambda → DynamoDB (30 days), a DLQ alarm; the Control API's `ListDeviceLocations` reads it; exact positions, never logged |
| Geolocation | `cdk/lib/geolocation_stack.ts` | Network position (LLD 18): IoT rule on `gps.network_scan` events → SQS → `Geolocation` Lambda → BeaconDB → `helios-location-history` (`network` rows and `NETWORK#LATEST`), a DLQ alarm (not deployed yet); scans and positions never logged |
| AptRepository | `cdk/lib/apt_repository_stack.ts` | Helios APT repository (S3 + CloudFront) and `helios-apt-publisher` for helios's `v*` tags, plus `helios-packages-publisher` and `helios-console-publisher` |

## Check your work

```sh
cd cdk && npm ci && npm run build && npm run lint && npm test && npx cdk synth
cd lambda && ./gradlew check     # needs JDK 25 and the contract submodule
```

`cdk synth` needs the Lambda zips (`./gradlew lambdaZip`). After moving the contract
submodule, run `./gradlew :model:clean` first: the Smithy code generation's cache doesn't notice
a contract change (CI starts clean). CI runs the CDK checks, a synth and
the Java build; at least 90% line coverage in both.

## Deploying

Only through `.github/workflows/deploy.yml`, started by hand from `main`
(`gh workflow run deploy.yml --ref main`), and only when the owner asks. Never run
`cdk deploy` locally. The workflow assumes the shared `GitHubActionsRole` (owned by kench/Kenley)
through GitHub OIDC with this repository's immutable subject.

## Control API design

- Changes reach devices only as AWS IoT commands (`IOT_COMMANDS` in `cdk/lib/bootstrap_stack.ts`,
  named `helios-<module>-<name>-v<n>`). A new command is added to helios-contract first, released,
  and then added here.
- Reads come from the device shadows. A stream's `desired` comes from the device's own report
  (`desired` and `overrides`), so changes made on a board's own console show up; the settings
  store is only a fallback for streams the device hasn't reported (#62).
- Power commands (`RebootDevice`, `PowerOffDevice`) and other non-idempotent commands are never
  retried.

## Rules

- Conventional Commits for commits and PR titles; squash merges.
- Temporary simplifications that must not be reversed silently: the default execute-api domain
  (no custom domain), PINs in DynamoDB (no KMS key), no WAF, Secrets Manager for device secrets,
  and `helios-provisioning`'s grant to send commands (remove once operators use `helios-operator`).
- DynamoDB tables: `TableClass.STANDARD`, on-demand billing, no point-in-time recovery, retained.
- S3 buckets use the account-regional namespace (`bucketNamePrefix` + `BucketNamespace.ACCOUNT_REGIONAL`).
- TypeScript: Google style (gts), named exports, `snake_case` files. Java: Google Java Style,
  current stable Gradle, JUnit, JaCoCo and Mockito.
- IAM grants stay least-privilege and are asserted exactly in the tests.
- Team IDs (the admin team's included: it's the SSM parameter `/helios-cloud/admin-team-id`),
  the people on teams, and the Twitch channels the identity provider's rules name stay out of
  this repository, its pull requests and anything else public; tests use made-up team IDs.
- Team access (`TEAM_ACCESS_MODE`) changes only with the owner's OK: `on` refuses token callers
  whose teams have no access, so check the devices' `access` first.
- SBOMs: `cdk/sbom.cdx.json` (the CDK app's npm packages) and `lambda/sbom.cdx.json` (the
  Lambdas' runtime jars), both CycloneDX. A PR that changes `cdk/package*.json` or the Lambdas'
  Gradle files or versions regenerates them with `.github/scripts/sbom.sh` (needs npm, `jq` and
  JDK 25); the SBOM workflow fails otherwise. On
  Dependabot PRs the workflow commits them itself.

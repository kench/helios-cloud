# helios-cloud

The cloud side of Helios: a CDK app for the AWS resources Helios devices use, and the bootstrap
service's Lambdas. The design is in the Helios design pages in Notion: the High-Level
Design, LLD 2 (section 8, cloud infrastructure) and the Bootstrap API (section 7).
Current status: *Helios - Project Status and Handoff*. `AGENTS.md` summarizes the stacks, checks,
deploy rules and conventions for coding agents.

The `HeliosCloud` stack holds one nested stack for each group of resources:

- `DeviceIdentity`: the AWS IoT policy for device certificates (`helios-device-policy`), and the
  IAM role and role alias (`helios-device-role-alias`) that devices get temporary AWS credentials
  through. Each device can use only its own client ID, topics and shadows.
- `ScannerAccess`: the scanner's access to SOBA's DynamoDB tables for the ticket check-in (Helios
  LLD 14). The `helios-scanner` role may only `PutItem`/`GetItem` on `BarcodeScans` and `GetItem`
  on `BevyTickets`, `TwitchAccountsBevyTickets` and `TwitchAccounts` (SOBA's own stack,
  kench/soba-cdk, owns the tables). Its role alias, `helios-scanner-role-alias` (output
  `ScannerRoleAlias`), goes in a scanner's `[aws] role_alias`, and `helios-scanner-policy`, the
  only IoT policy that lets a certificate use it, is attached to scanner certificates besides
  `helios-device-policy`. Other devices can't get the role.
- `Provisioning`: the `helios-provisioning` role, which can only create AWS IoT things and
  certificates and attach them (to a thing and to an IoT policy), and the `helios-provisioner`
  IAM user, which can only assume that role (and `helios-operator`) and sign in to the AWS CLI
  with `aws login`. The user's console password and MFA device are set in the IAM console, not in
  CDK, and it has no access keys. **Temporarily**, `helios-provisioning` can also send commands
  (as `helios-operator` can), so a freshly provisioned scanner can be checked with `helios.ping`
  from the same profile; that grant goes once operators use `helios-operator`.
- `Operator`: the `helios-operator` role, which can publish Helios commands
  (`helios/<thing>/cmd/<module>`) and read the responses (`helios/<thing>/rsp/<module>`) over
  MQTT, connecting with a client ID that starts with `helios-operator-` (LLD 2, section 7.2).

- `Bootstrap`: the bootstrap service (Bootstrap API, section 7). The device API Lambda (`java25`,
  ARM64), the admin API Lambda and the control API Lambda (HLD section 7.3) behind one regional
  REST API, with the `devices`, `mac_index` and `challenges` DynamoDB
  tables. The API is dual-stack (IPv4 and IPv6) on its `execute-api` name; Helios 0.10.0 and later
  connect with Happy Eyeballs. For now it uses the API's default `execute-api` domain (stage `dev`), keeps PINs in the
  `devices` table under DynamoDB's encryption at rest, and is protected only by stage throttling
  (10 requests a second, bursts of 20). The stack output `BootstrapUrl` is the value for Helios's
  `bootstrap.url`. The device routes are open, except `GET /v1/device/egress` (LLD 3, section
  3.1): an IAM-signed mock integration that only the device role may call, answering
  `{"address": <the caller's address as API Gateway saw it>, "atMs": <request time>}` so
  Helios learns each uplink's public address; the admin routes (`/v1/admin/devices…`) need a
  SigV4 signature, and `helios-provisioning` may call the routes in `PROVISIONING_ROUTES` only
  (not `DeleteDevice` or `SetDeviceStatus`). The
  control routes (`/v1/control/…`) need a SigV4 signature too, and `helios-operator` may call
  them all.
  A topic rule on AWS IoT's lifecycle events (`$aws/events/presence/+/+`) invokes the presence
  Lambda (the control API's package, `PresenceHandler`), which keeps each device's `presence`
  (connected or not, and when that changed) in its `devices` record; the control API returns it
  as `connected` and `connectionChangedAt`, in GetDevice and ListDevices and in every read served
  from the device's last report (inputs, profiles, location, uplinks, Wi-Fi, streams, cameras). It may
  only query the `thingName` index and write `presence`. A device's state is unknown until it next
  connects or disconnects.
  The same control routes are also served for browsers (the console) by an HTTP API,
  `helios-control-tokens` (output `ControlTokenApiUrl`; dual-stack, throttled like the REST API):
  its JWT authorizer takes access tokens from kench/identity-provider (Cognito; issuer in
  `bin/helios_cloud.ts`) issued for the Helios Control API, `aud`
  `https://helios-control.services.kenley.tv` (a client gets it by sending that as RFC 8707's
  `resource`), and each route needs a scope: `…/read` for reads, `…/write` for changes (401 for a
  bad token, 403 for a missing scope). CORS allows only the console's origin and
  `http://localhost:5173`. It calls the same Lambda with payload format 1.0, and the audit line
  names a token's caller as `<idp_iss>#<idp_sub>`. `helios-provisioning` may read the control API's
  log group, the audit log (output `ControlAuditLogGroup`; `FilterLogEvents`, `GetLogEvents` and
  `DescribeLogStreams` on it only).
  Which devices a token's caller may use comes from their teams (Helios LLD 16): the identity
  provider puts each team in the token as a scope (`…/team/<team ID>`), and each `devices` record's
  `access` map, set with the admin API's `SetDeviceAccess` (`PUT /v1/admin/devices/{id}/access`),
  gives teams `read` or `write` (`write` implies `read`). The admin team, whose ID is the SSM
  parameter `/helios-cloud/admin-team-id` (made by hand, read at each deploy, kept out of this
  repository), may use every device. A device the caller can't read is `DeviceNotFound`, one they
  can only read is `AccessDenied` (403), and ListDevices lists only what they can read.
  `TEAM_ACCESS_MODE` in `lib/bootstrap_stack.ts` is `off`, `log` (decide and write the decision
  in the audit line as `teams`, `access` and `grantedBy`, but refuse nothing) or `on`. IAM callers
  may use every device.
- `StreamMetrics`: stream metrics (Helios LLD 15). The topic rule `StreamMetricsRule` takes
  every device's `stream.metrics` events (`helios/+/evt/stream`; one 10 s window each, while a
  stream is live) with the topic's thing as `topic_thing` and puts them on an SQS queue (SSE-SQS,
  4 days; a dead-letter queue after 5 receives, 14 days); its errors go to the log group
  `/helios/iot-rules/stream-metrics-errors`, and its role may only send to that queue and write
  that log group. The `StreamMetrics` Lambda (`java25`, ARM64, `lambda/stream-metrics`; batches of
  up to 100, 10 s window, partial batch failures, at most 2 at once) checks each event against the
  contract (invalid ones, windows from things that aren't registered devices and windows older
  than 14 days are logged and dropped, not retried), then stores the window and its session's
  summary in the table in one transaction, so a duplicate is never counted twice. No CloudWatch
  metrics per device or stream (owner, 2026-12-28): per-stream figures live in DynamoDB only.
  The table `helios-stream-metrics` (on-demand, Standard, no PITR, retained; named, so the
  Control API can be given it without the two nested stacks referring to each other) holds session summaries
  (`DEVICE#<device>#STREAM#<stream>`, `SESSION#<ulid>`, 28 days) and windows (`SESSION#<ulid>`,
  `W#<seq>`, 14 days), both expired by TTL (`expires_at`). The Control API's `ListStreamSessions`
  and `GetStreamMetrics` (`GET …/streams/{streamId}/sessions` and `…/metrics`) read it, and may
  only get and query it. The Lambda may only query the devices table's `thingName` index and get
  and put items in its own table. The alarm `StreamMetricsDlq` watches the dead-letter queue (no
  actions yet; its state changes reach EventBridge).
- `LocationHistory`: location history (Helios LLD 17). The topic rule `LocationHistoryRule`
  takes every device's accepted `gps` shadow updates that hold a 2D or 3D fix
  (`$aws/things/+/shadow/name/gps/update/accepted`; each is the full snapshot, sent every 25 m
  (at most every 10 s) while moving and hourly while still), selecting only the `fix`, the
  satellites used, the topic's thing as `topic_thing` and `received_at`, and puts them on an SQS
  queue (SSE-SQS, 4 days; a dead-letter queue after 5 receives, 14 days); its errors go to
  `/helios/iot-rules/location-history-errors`, and its role may only send to that queue and write
  that log group. The `LocationHistory` Lambda (`java25`, ARM64, `lambda/location-history`;
  batches of up to 100, partial batch failures, at most 2 at once) looks each fix's device up by
  thing name every time (not remembered, so a deleted device gets nothing new) and puts it in the
  table; fixes without a position in range and fixes from things that aren't registered devices
  are logged and dropped. Its log lines name the device and the fix's time, never a position. The
  table `helios-location-history` (on-demand, Standard, no PITR, retained; named, as the metrics
  table is) holds one item per fix (`DEVICE#<device>`, `T#<fix time to the ms>`, so a fix sent
  twice is stored once), expired by TTL (`expires_at`) 30 days after it was received. The
  Lambda may only query the devices table's `thingName` index and put items in its own table.
  The admin API's `DeleteDevice` deletes the device's items (before and after the record, since
  a disabled device may still be connected) and may only query and batch-write the table. The
  alarm `LocationHistoryDlq` watches the dead-letter queue (no actions yet). The Control API's
  `ListDeviceLocations` (`GET …/devices/{deviceId}/locations`) reads it and may only query it.
  Since LLD 18 each GPS row also has `source` `gps` and the device's `quality` (`good` or `poor`)
  when it sent one.
- `Geolocation`: positions from devices' Wi-Fi and Bluetooth scans (Helios LLD 18). The topic rule
  `GeolocationRule` takes every device's `gps.network_scan` events (`helios/+/evt/gps`, at most 20
  access points and 20 beacons, addresses and signals only) with the topic's thing as
  `topic_thing` and `received_at`, and puts them on an SQS queue (SSE-SQS, 4 days; a dead-letter
  queue after 5 receives, 14 days); its errors go to `/helios/iot-rules/geolocation-errors`. The
  `Geolocation` Lambda (`java25`, ARM64, `lambda/geolocation`, not in a VPC; batches of up to 5,
  partial batch failures, at most 2 at once, 60 s) checks each scan against helios-contract's
  `gps-events-v1.json` rules, looks its device up by thing name every time, and asks BeaconDB
  (`POST https://api.beacondb.net/v1/geolocate`, every fallback off, a generic User-Agent, nothing
  ever submitted). It asks at most once a minute per device, reuses the last answer for the same
  set of addresses for 15 minutes, and never asks about an empty scan. A found position goes in
  `helios-location-history` as a `network` row (mode `2d`, the accuracy as
  `horizontal_error_m`); every lookup, found or not, replaces the device's `NETWORK#LATEST` item,
  which sorts before the `T#` rows. BeaconDB failing (5xx, 429, a timeout) is retried by SQS; a
  404 or 400 is `not_found`. The Lambda may only query the devices table's `thingName` index and
  get and put items in the location table; `DeleteDevice`'s purge covers its items too. Its log
  lines have the device, the counts and the outcome, never an address or a position. The alarm
  `GeolocationDlq` watches the dead-letter queue (no actions yet).
- `AptRepository`: the public APT repository the Debian devices (relay and transcoder) install
  Helios from. A private, versioned S3 bucket in the account-regional namespace
  (`helios-apt-<account>-<region>-an`; replaced versions kept 30 days) behind a CloudFront
  distribution with origin access control, on its default domain over HTTPS (output
  `AptRepositoryUrl`). The helios repo's release workflow, run for a `v*` tag, assumes
  `helios-apt-publisher` through GitHub's OIDC provider (immutable subject
  `repo:kench@34564/helios@1464316682:ref:refs/tags/v*`). It may only read and write `pool/`,
  `dists/` and `keys/` (no deletes) and invalidate the distribution. Packages are signed by that
  workflow, so APT verifies them whatever the transport. The outputs `AptBucketName`,
  `AptDistributionId` and `AptPublisherRoleArn` are for the workflow. A second publisher,
  `helios-packages-publisher` (output `AptPackagesPublisherRoleArn`), is for kench/helios-packages'
  release tags (`<package>/<version>`, subject
  `repo:kench@34564/helios-packages@1466772735:ref:refs/tags/*/*`): it may only read and write its
  own `trixie` suite (`pool/trixie/`, `dists/trixie/`) and its key
  (`keys/helios-packages-archive-keyring.asc`), which has its own signing key. A third,
  `helios-console-publisher` (output `AptConsolePublisherRoleArn`), is for kench/helios-console's
  `v*` tags (subject `repo:kench@34564/helios-console@1475083171:ref:refs/tags/v*`): the same
  limits for its `console` suite (`pool/console/`, `dists/console/`) and its key
  (`keys/helios-console-archive-keyring.asc`). It publishes the `helios-console` package, the
  console the boards serve themselves.
- `Console`: the Helios console, the Control API's web UI (kench/helios-console, the `console/`
  submodule). Its built site (`console/build/client`) goes into a private S3 bucket in the
  account-regional namespace (`helios-console-…`), behind a CloudFront distribution with origin
  access control, on its default domain over HTTPS (output `ConsoleUrl`). Paths that aren't files
  get `index.html`, for the app's own routes. Files under `assets/` (hashed names) are cached for a
  year, while `index.html` is checked on every load, and each deploy invalidates the distribution.
  The content security policy allows only the console's own origin, plus the inline scripts React
  Router writes into `index.html`, by SHA-256 hash computed at synth time. A custom domain needs an
  ACM certificate in us-east-1, made by hand, and DNS records pointing at the distribution:
  `ConsoleDomain` (`names`, `certificateArn`) in `bin/helios_cloud.ts`.
  The console's settings are `config.json` beside the site, written at deploy time by
  `ConsoleConfig` (its own nested stack, since it needs the Control API for browsers' URL):
  `apiUrl`, and `auth` (the identity provider's domain, the console's client ID, the `resource` and
  the scopes; `IDENTITY_PROVIDER` in `bin/helios_cloud.ts`, from kench/identity-provider's outputs).
  The CSP's `connect-src` adds the identity provider's domain and
  `https://*.execute-api.us-west-2.amazonaws.com` (the API can't be named exactly there without a
  cycle; a custom domain will narrow it).

## Layout

```
contract/             git submodule: helios-contract (the Smithy model), pinned to a release tag
console/              git submodule: helios-console (the console's site), pinned to a commit on main
lambda/               the Lambdas (Java 25, Gradle)
  model/                Java types generated from the contract with Smithy Java
  common/               shared by the Lambdas: restJson1 over API Gateway, IDs, log lines, keys,
                        the device lookup by thing name and the metrics and location table layouts
  device-api/           the device API Lambda: Bootstrap and AnswerChallenge
  admin-api/            the admin API Lambda: RegisterDevice, GetDevice, SetDeviceStatus, DeleteDevice
  control-api/          the control API Lambda: devices, inputs, profiles and streams for operators,
                        and the presence Lambda that records whether devices are connected
  stream-metrics/       the stream metrics Lambda: stores stream.metrics windows and session summaries
  location-history/     the location history Lambda: stores the fixes in devices' gps shadow updates
  geolocation/          the geolocation Lambda: looks devices' network scans up with BeaconDB
cdk/                  CDK app (TypeScript), generated with `cdk init app --language typescript`
  bin/helios_cloud.ts   entry point: the HeliosCloud stack in us-west-2
  lib/                  the stack and its nested stacks
  test/                 Jest tests (*_test.ts) on the synthesized template
  AGENTS.md             notes for coding agents (from cdk init, adapted)
.github/workflows/    CI (ci.yml) and the manual deploy (deploy.yml)
```

## Development

Needs Node.js 26 (`cdk/.nvmrc`).

```sh
cd cdk
npm ci
npm run build   # type-check (tsc)
npm run lint    # gts: Google TypeScript style
npm run fix     # apply gts formatting fixes
npm test        # Jest with coverage; fails below 90% line coverage
npx cdk synth   # synthesize the CloudFormation template into cdk.out/ (needs the Lambda zip below
                # and the console's build: npm ci && npm run build in console/)
```

`npx cdk deploy` changes the real AWS account. Don't run it unless a change is meant to be
deployed.

## Deploying

Deploys run from GitHub Actions (`.github/workflows/deploy.yml`), only when started by hand from
`main`. Merging a PR doesn't deploy it.

```sh
gh workflow run deploy.yml --ref main
gh run watch
```

The job type-checks and tests, prints `cdk diff`, then runs `cdk deploy`. It signs in to AWS with
GitHub's OIDC token as `GitHubActionsRole`, the role `Kenley/CDK` deploys with. That role's trust
policy must allow this repository's `main` branch. The repository uses GitHub's immutable OIDC
subject, which has the owner and repository IDs instead of only their names, so the trust
policy's `token.actions.githubusercontent.com:sub` value is:

```
repo:kench@34564/helios-cloud@1463717924:ref:refs/heads/main
```

`gh api repos/kench/helios-cloud/actions/oidc/customization/sub` shows the prefix.

### Java

Needs a JDK 25 and the `contract` submodule (`git submodule update --init`, or clone with
`--recurse-submodules`). Gradle 9.9.2 comes from the wrapper.

```sh
cd lambda
./gradlew check         # Spotless, Checkstyle, tests, at least 90% line coverage
./gradlew spotlessApply # apply google-java-format
```

`lambda/model` generates Java types for the Bootstrap and Control APIs from the Smithy model in
`contract/` with Smithy Java's type code generation (`smithy-build.json`): the Bootstrap API's in
`tv.kenley.helios.cloud.model`, and the Control API's (namespace `tv.kenley.helios.control`,
projection `control`) in `tv.kenley.helios.cloud.control.model`, since both have shapes such as
`GetDeviceInput`. Each projection has a selector; their `SchemaIndex` service files are merged. Its test reads every protocol test
in the model and checks that each body round-trips through the generated types. Generated code
is excluded from Checkstyle, Spotless and coverage.

`cdk synth` and `cdk deploy` need the Lambda packages first: `./gradlew lambdaZip` in `lambda/`. CI's Synth job and the deploy workflow build it.
Archives are reproducible, so an unchanged Lambda keeps its asset hash and isn't redeployed.

`lambda/device-api` is the device API Lambda (Bootstrap API, section 3). Its handler is
`tv.kenley.helios.cloud.device.DeviceApiHandler::handleRequest`, behind an API Gateway REST API
with Lambda proxy integration. `./gradlew :device-api:lambdaZip` builds the deployment package,
`device-api/build/lambda/device-api.zip`. It reads its DynamoDB tables and default AWS settings
from environment variables (`Settings.java`), and the item layout is documented in
`DeviceStore.java`. Tests use Mockito, loaded as a Java agent.

`lambda/admin-api` is the admin API Lambda (Bootstrap API, section 4), for provisioning scripts
and operators: `RegisterDevice`, `GetDevice`, `SetDeviceStatus`, `SetDeviceAccess` and
`DeleteDevice` so far. Its
handler is `tv.kenley.helios.cloud.admin.AdminApiHandler::handleRequest`, and
`./gradlew :admin-api:lambdaZip` builds `admin-api/build/lambda/admin-api.zip`. Registration and
deletion are DynamoDB transactions over the device record and its `mac_index` entries, so a MAC
never belongs to two records. Responses never include the PIN, and each call writes an audit line
with the caller's IAM ARN.

`lambda/control-api` is the control API Lambda (HLD section 7.3), under `/v1/control`, IAM-signed;
callers assume `helios-operator` (`grantControl`). Its handler is
`tv.kenley.helios.cloud.control.ControlApiHandler::handleRequest`, and
`./gradlew :control-api:lambdaZip` builds `control-api/build/lambda/control-api.zip`. It reads the
devices table (never reading PINs) and writes only a device's `name` and `updatedAt` there
(`SetDeviceName`, `DeleteDeviceName`: a label for people, not a change to the device; its IAM grant
allows `UpdateItem` on those attributes only, with nothing read back), reads the `gps`, `helios`, `net` and `stream` shadows,
and changes streams with commands (contract `device.smithy`: `helios-stream-start-v1`, `-stop-v1`,
`-update-v1`; `StreamCommands.java`), the only way it changes a stream: the device
applies a change whole or refuses it whole (`StreamChangeRefused`, 409) within 10 s, or the call
fails with `DeviceUnreachable` (504); nothing is queued. A destination goes to the device sealed to
its key. What was set is kept in the `ControlSettings` table (`SettingsStore`, encrypted at rest;
also Wi-Fi passphrases), which GetStream and ListWifiNetworks show to operators. The `stream`
shadow is only read; the Control API writes no shadow. Stream changes need Helios 0.17.0 or later
(0.16.0 still reads desired state left in its shadow), and a Helios before 0.16.0 answers an update
with `DeviceStateUnavailable`. `pending` is always false and `rejected` is never
set (the contract deprecates `pending`). Changes answer 202 (Notion: *Helios - State Management:
Tenets and Practices*).
Destinations are SRT or SRTLA URLs only, checked by `Destinations.java` and stored in a normal
form. Each call writes an audit line with the caller's IAM ARN, and a destination change also
records the new destination. `GetStreamStatus` (`GET …/streams/{streamId}/status`) asks the
device for the stream as it is now with its encoder's recent log lines: the command
`helios-stream-status-v1` (Helios's `stream.status`, in every Helios since 0.2.0), run as the Wi-Fi
commands below are. It records nothing; the recording, which `stream.status` leaves out, comes from
the shadow. A device that doesn't answer, or whose stream daemon doesn't, gives
`DeviceUnreachable`.

Location (LLD 10): `GetDeviceLocation` (`GET …/devices/{deviceId}/location`) reads the `gps`
shadow into the contract's fix, last fix, receivers and satellites (`GpsShadow.java`); 409
`DeviceStateUnavailable` when the device has never reported gps. It returns the device's exact
position, so nothing logs it: the audit line has the operation and result only. Each fix has
the device's `quality` when it sent one (LLD 18; a value the contract doesn't know is left out),
and `networkLocation` is the device's latest network lookup from `helios-location-history`'s
`NETWORK#LATEST` item (`found` with a position and accuracy, or `not_found`), left out when there's
none or it has expired.

Location history (LLD 17): `ListDeviceLocations` (`GET …/devices/{deviceId}/locations`) reads a
device's fixes from `helios-location-history`, newest first (`LocationHistoryReader.java`):
`startTime` (inclusive, 30 days ago when absent) to `endTime` (exclusive, now when absent), up to
`maxResults` (1 to 500, 100 when absent) a page, with a `nextToken` that names the last key
read. Items past `expires_at` that TTL hasn't deleted yet are filtered out, and a page makes at
most 10 queries, so it can come back short with a `nextToken`. It works while the device is
offline, needs `read` like the other reads, and, as `GetDeviceLocation`, never logs a position.
Each record has its `source` (`gps` or `network`; rows from before LLD 18 have none) and a GPS
fix's `quality`.

Uplinks (LLD 3): `GetDeviceUplinks` (`GET …/devices/{deviceId}/uplinks`) reads the `net` shadow's
interfaces and the `stream` shadow's SRTLA outputs (`UplinksShadow.java`): each interface's kind,
state, IPv4 addresses, default-route metric, source routing, Wi-Fi network, public IPv4 check, and
whether each running bond has it bonded or in standby. Public addresses are personal data: the
address is returned only with `?includePublicAddresses=true` and never logged;
`sharesPublicAddressWith` (interface names) always comes back. 409 `DeviceStateUnavailable` when
the device has never reported its interfaces.

Wi-Fi networks (LLD 3, section 10): `ListWifiNetworks` reads the `net` shadow; `SetWifiNetwork`
and `DeleteWifiNetwork` are **AWS IoT command executions**, not shadow writes (LLD 2, section
7.3): the stack defines the commands `helios-net-wifi-set-v1` and `helios-net-wifi-remove-v1` (versioned, since AWS can't change a command's payload in place and holds a deleted ID for 12 hours; one payload
template: `{"module", "name", "timeout_s", "args"}`, `args` base64 of the arguments' JSON), the
Lambda starts an execution (10 s timeout) and polls for the device's answer, and a device that
doesn't answer gives `DeviceUnreachable`. A passphrase is **sealed to the device** first, because
AWS keeps executions: HPKE (RFC 9180; DHKEM(P-256, HKDF-SHA256), HKDF-SHA256, AES-128-GCM) to the
`secrets_key` in its `helios` shadow, `info` `helios secret v1 <thing>`, AAD
`wifi.passphrase <ssid>` (`Sealing.java`, JDK primitives only, checked against RFC 9180's
vectors). The plaintext is never stored or logged; the audit line has the SSID. The device policy
allows the `$aws/commands/things/<thing>/executions/…` topics, and the Lambda may start and read
executions of only the Helios commands the stack defines.

Reboot and power-off: `RebootDevice` (`POST …/reboot`) and `PowerOffDevice` (`POST …/power-off`)
run `helios-power-reboot-v1` and `helios-power-poweroff-v1` the same way, with `{"force": bool}`.
The device answers at once and goes down about 5 s later: 202 `{action, at}`. Without `force` it
refuses while a stream is live (409 `DevicePowerRefused`, `streams_live` with `liveStreams`); a
Helios without the power module gives `unsupported`. They're never retried, since a device that
didn't answer in time may still be going down. The audit line records whether it was forced.

Cameras (contract `Camera` resource): PTZ cameras on a device's LAN that take VISCA over IP.
`ListCameras` (`GET …/cameras`) reads the `ptz` shadow, in camera ID order, leaving out entries
that don't fit `CameraSummary`. `PutCamera` and `DeleteCamera` (`PUT`/`DELETE …/cameras/{cameraId}`),
`HomeCamera` (`POST …/home`), `RecallCameraPreset` and `SaveCameraPreset`
(`POST …/presets/{preset}/recall` and `…/save`) run `helios-ptz-camera-set-v1`,
`-camera-remove-v1`, `-home-v1`, `-preset-recall-v1` and `-preset-save-v1` the same way and answer
200. The device sends the VISCA command and checks the camera's address is a local one; the cloud
never contacts a camera. Its refusals become `CameraRefused` (409, `reason`), `unknown_camera`
becomes `CameraNotFound` (404), and a Helios without the ptz module gives `unsupported`. The
audit line records the camera and preset.

## Standards

- TypeScript follows the [Google TypeScript Style Guide](https://google.github.io/styleguide/tsguide.html)
  and the TypeScript handbook's
  [Do's and Don'ts](https://www.typescriptlang.org/docs/handbook/declaration-files/do-s-and-don-ts.html),
  with Google's guide taking precedence. gts checks it in CI. File names are `snake_case`.
- Java (the bootstrap Lambdas, later) follows the
  [Google Java Style Guide](https://google.github.io/styleguide/javaguide.html), on Java 25.
- At least 90% line coverage.
- Commit messages and PR titles use [Conventional Commits](https://www.conventionalcommits.org/en/v1.0.0/)
  (scopes `cdk`, `lambda`, `ci`, `deps`). PRs are squash-merged.

TypeScript is pinned to 6.0: gts lints through typescript-eslint, which supports TypeScript up to
6.0, and ts-jest supports versions below 7.

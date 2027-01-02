/**
 * @fileoverview The bootstrap service (Bootstrap API, section 7): the device,
 * admin and control API Lambdas behind one API Gateway REST API, and the
 * DynamoDB tables for device records, the MAC index and challenges. The
 * control API (HLD section 7.3) lives here, under /v1/control, so the three
 * share one endpoint, stage and (later) domain and WAF. A topic rule on AWS
 * IoT's lifecycle events keeps each device's `presence` in its record, which
 * the control API returns as whether it's connected.
 *
 * Temporary simplifications (Bootstrap API, section 7): the API uses its
 * default execute-api domain (no custom domain or ACM certificate), PINs are
 * stored in the devices table with DynamoDB's encryption at rest rather than
 * a dedicated KMS key, and there's no AWS WAF, only stage throttling.
 */

import {Duration, NestedStack, RemovalPolicy} from 'aws-cdk-lib';
import type {NestedStackProps} from 'aws-cdk-lib';
import {
  AuthorizationType,
  EndpointType,
  IpAddressType,
  LambdaIntegration,
  MockIntegration,
  PassthroughBehavior,
  RestApi,
} from 'aws-cdk-lib/aws-apigateway';
import {
  AttributeType,
  Billing,
  ProjectionType,
  TableClass,
  TableV2,
} from 'aws-cdk-lib/aws-dynamodb';
import {Grant, PolicyStatement, ServicePrincipal} from 'aws-cdk-lib/aws-iam';
import type {IGrantable} from 'aws-cdk-lib/aws-iam';
import {CfnCommand, CfnTopicRule} from 'aws-cdk-lib/aws-iot';
import {Architecture, Function, Runtime} from 'aws-cdk-lib/aws-lambda';
import type {Code} from 'aws-cdk-lib/aws-lambda';
import {LogGroup, RetentionDays} from 'aws-cdk-lib/aws-logs';
import {StringParameter} from 'aws-cdk-lib/aws-ssm';
import type {Construct} from 'constructs';

import {ControlTokenApi} from './control_token_api';
import {LOCATION_TABLE_NAME} from './location_history_stack';
import {METRICS_TABLE_NAME} from './stream_metrics_stack';

/**
 * The API stage. With the default execute-api domain the stage is part of
 * the URL, so Helios's `bootstrap.url` is `<api>/dev/v1`.
 */
export const BOOTSTRAP_STAGE = 'dev';

/** Stage throttling, until AWS WAF rate limits are added. */
export const THROTTLE_RATE_PER_SECOND = 10;
export const THROTTLE_BURST = 20;

/** The device API Lambda's handler (lambda/device-api). */
export const DEVICE_API_HANDLER =
  'tv.kenley.helios.cloud.device.DeviceApiHandler::handleRequest';

/** The admin API Lambda's handler (lambda/admin-api). */
export const ADMIN_API_HANDLER =
  'tv.kenley.helios.cloud.admin.AdminApiHandler::handleRequest';

/**
 * The egress echo's response (LLD 3, section 3.1): the caller's address as
 * API Gateway saw it (IPv4 or IPv6), and when, in milliseconds since the
 * epoch.
 */
export const EGRESS_RESPONSE_TEMPLATE =
  '{"address": "$context.identity.sourceIp", "atMs": $context.requestTimeEpoch}';

/** The control API Lambda's handler (lambda/control-api). */
export const CONTROL_API_HANDLER =
  'tv.kenley.helios.cloud.control.ControlApiHandler::handleRequest';

/**
 * The presence Lambda's handler: in the control API's package (the same
 * deployment package), it records AWS IoT's lifecycle events.
 */
export const PRESENCE_HANDLER =
  'tv.kenley.helios.cloud.control.PresenceHandler::handleRequest';

/**
 * Every client's connects and disconnects. A device's MQTT client ID is its
 * thing name; the handler ignores clients that aren't devices.
 */
export const PRESENCE_RULE_SQL =
  "SELECT clientId, eventType, timestamp, disconnectReason FROM '$aws/events/presence/+/+'";

/**
 * The device shadows the control API reads (`net` for the Wi-Fi networks and
 * GetDeviceUplinks, `gps` for GetDeviceLocation, `ptz` for ListCameras,
 * `synology` for a NAS's DSM in GetDevice); it writes none: changes are
 * commands.
 */
export const CONTROL_READ_SHADOWS: ReadonlyArray<string> = [
  'gps',
  'helios',
  'net',
  'ptz',
  'stream',
  'synology',
];

/**
 * The Helios commands the control API sends as AWS IoT command executions
 * (LLD 2, section 7.3): [module, name within the module].
 */
export const IOT_COMMANDS: ReadonlyArray<[string, string]> = [
  ['net', 'wifi.set'],
  ['net', 'wifi.remove'],
  ['net', 'cellular.set'],
  ['net', 'cellular.remove'],
  ['net', 'shaping.set'],
  ['stream', 'start'],
  ['stream', 'stop'],
  ['stream', 'update'],
  ['stream', 'status'],
  ['power', 'reboot'],
  ['power', 'poweroff'],
  ['ptz', 'camera.set'],
  ['ptz', 'camera.remove'],
  ['ptz', 'preset.recall'],
  ['ptz', 'preset.save'],
  ['ptz', 'home'],
];

/**
 * The version of every Helios command's AWS IoT definition, in its ID. A new
 * payload template means a new version: AWS can't change a command's payload in
 * place, and keeps a deleted command's ID for 12 hours (the first deploy's
 * rollback left `helios-net-wifi-set` taken).
 */
export const COMMAND_VERSION = 'v1';

/** The AWS IoT command ID for a Helios command: `helios-net-wifi-set-v1`. */
export function commandId(module: string, name: string): string {
  return `helios-${module}-${name.replace(/\./g, '-')}-${COMMAND_VERSION}`;
}

/**
 * Every Helios command's payload template: the module and name fixed, the
 * execution's timeout, and the arguments as one base64 string of their JSON,
 * so nothing in them needs escaping here. Placeholders sit in strings, since
 * the template must be valid JSON before substitution.
 */
export function payloadTemplate(module: string, name: string): string {
  return JSON.stringify({
    module,
    name,
    timeout_s: '${aws:iot:commandexecution::executionTimeoutSec}',
    args: '${aws:iot:commandexecution::parameter:args}',
  });
}

/**
 * The admin API routes provisioning needs: RegisterDevice and GetDevice;
 * UpdateDevice, to correct a record (its MACs, for example); to re-provision
 * a registered device (a new token for the same thing and device ID),
 * SetDevicePin and PutChallengeKey; and SetDeviceAccess, to choose which
 * teams may use a device (Helios LLD 16).
 */
export const PROVISIONING_ROUTES: ReadonlyArray<[string, string]> = [
  ['POST', '/v1/admin/devices'],
  ['GET', '/v1/admin/devices/*'],
  ['PUT', '/v1/admin/devices/*/pin'],
  ['PUT', '/v1/admin/devices/*/challenge-key'],
  ['PUT', '/v1/admin/devices/*/access'],
  ['PATCH', '/v1/admin/devices/*'],
];

/**
 * Team access for token callers of the Control API (Helios LLD 16, section
 * 9): `off` (anyone the identity provider signs in may use every device),
 * `log` (decide and audit, but refuse nothing) or `on` (refuse). Set it back
 * to `log` to stop refusing.
 */
export const TEAM_ACCESS_MODE: 'off' | 'log' | 'on' = 'on';

/**
 * The SSM parameter (a String, made by hand) holding the admin team's ID: the
 * identity provider's team that may use every device. It's kept out of this
 * repository, and read at each deploy.
 */
export const ADMIN_TEAM_PARAMETER = '/helios-cloud/admin-team-id';

/**
 * Every table: the Standard table class and on-demand billing. No
 * point-in-time recovery.
 */
const TABLE_SETTINGS = {
  tableClass: TableClass.STANDARD,
  billing: Billing.onDemand(),
};

/** AWS settings sent to devices whose record has none of its own. */
export interface DefaultAwsSettings {
  /** The AWS IoT Core data endpoint (`iot:Data-ATS`). */
  readonly iotEndpoint: string;
  /** The AWS IoT credentials provider endpoint. */
  readonly credentialsEndpoint: string;
  /** The role alias devices get credentials through. */
  readonly roleAlias: string;
}

/** Settings for {@link BootstrapStack}. */
export interface BootstrapStackProps extends NestedStackProps {
  /** The device API's deployment package (`gradlew :device-api:lambdaZip`). */
  readonly deviceApiCode: Code;
  /** The admin API's deployment package (`gradlew :admin-api:lambdaZip`). */
  readonly adminApiCode: Code;
  /** The control API's deployment package (`gradlew :control-api:lambdaZip`). */
  readonly controlApiCode: Code;
  /** AWS settings for devices whose record has none. */
  readonly defaultAws: DefaultAwsSettings;
  /**
   * The Control API for browsers, with identity provider access tokens
   * ({@link ControlTokenApi}).
   */
  readonly controlTokens: {
    /** The identity provider's issuer, as tokens carry it in `iss`. */
    readonly issuer: string;
    /** The origins that may call it from a browser. */
    readonly allowedOrigins: string[];
  };
}

/** The nested stack for the bootstrap service. */
export class BootstrapStack extends NestedStack {
  /** Device records, keyed by deviceId, including PINs. */
  readonly devices: TableV2;

  /** One item per MAC, pointing to its device record. */
  readonly macIndex: TableV2;

  /** Issued challenges, removed by TTL after they expire. */
  readonly challenges: TableV2;

  /**
   * What the Control API last set on each device (a stream's settings, a
   * Wi-Fi network's passphrase), keyed by deviceId and item
   * (`stream#<id>`, `wifi#<ssid>`). Holds secrets that operators may read
   * back (owner, 2026-11-26), encrypted at rest.
   */
  readonly controlSettings: TableV2;

  /** The device API Lambda. */
  readonly deviceApi: Function;

  /** The admin API Lambda. */
  readonly adminApi: Function;

  /** The control API Lambda. */
  readonly controlApi: Function;

  /** The Lambda that records whether each device is connected. */
  readonly presence: Function;

  /** The topic rule that sends it AWS IoT's lifecycle events. */
  readonly presenceRule: CfnTopicRule;

  /**
   * The control API's log group: its audit log (one `control-audit` line per
   * call, with the caller), and its errors.
   */
  readonly controlAuditLog: LogGroup;

  /** The REST API. */
  readonly api: RestApi;

  /** The base URL for Helios's `bootstrap.url`, ending in `/v1`. */
  readonly bootstrapUrl: string;

  /** The Control API for browsers, with access tokens. */
  readonly controlTokenApi: ControlTokenApi;

  constructor(scope: Construct, id: string, props: BootstrapStackProps) {
    super(scope, id, {
      description: 'Helios bootstrap service: device API, Lambda, DynamoDB',
      ...props,
    });

    // Device records and the MAC index are the service's state: keep them if
    // the stack is ever deleted.
    this.devices = new TableV2(this, 'Devices', {
      ...TABLE_SETTINGS,
      partitionKey: {name: 'deviceId', type: AttributeType.STRING},
      globalSecondaryIndexes: [
        {
          // For the admin API's ListDevices?thingName=… and uniqueness checks.
          indexName: 'thingName',
          partitionKey: {name: 'thingName', type: AttributeType.STRING},
          projectionType: ProjectionType.KEYS_ONLY,
        },
      ],
      removalPolicy: RemovalPolicy.RETAIN,
    });
    this.macIndex = new TableV2(this, 'MacIndex', {
      ...TABLE_SETTINGS,
      partitionKey: {name: 'mac', type: AttributeType.STRING},
      removalPolicy: RemovalPolicy.RETAIN,
    });
    this.challenges = new TableV2(this, 'Challenges', {
      ...TABLE_SETTINGS,
      partitionKey: {name: 'challengeId', type: AttributeType.STRING},
      timeToLiveAttribute: 'expiresAt',
      removalPolicy: RemovalPolicy.DESTROY,
    });
    this.controlSettings = new TableV2(this, 'ControlSettings', {
      ...TABLE_SETTINGS,
      partitionKey: {name: 'deviceId', type: AttributeType.STRING},
      sortKey: {name: 'item', type: AttributeType.STRING},
      removalPolicy: RemovalPolicy.RETAIN,
    });

    // The function's log group is also the audit log (Bootstrap API,
    // section 5): 30 days, the closest CloudWatch period to four weeks.
    const logGroup = new LogGroup(this, 'DeviceApiLogs', {
      retention: RetentionDays.ONE_MONTH,
    });
    this.deviceApi = new Function(this, 'DeviceApi', {
      description:
        'Helios bootstrap service: device API (Bootstrap, AnswerChallenge)',
      runtime: Runtime.JAVA_25,
      architecture: Architecture.ARM_64,
      handler: DEVICE_API_HANDLER,
      code: props.deviceApiCode,
      memorySize: 1024,
      // Helios gives up on a request after 10 s (LLD 1, section 3).
      timeout: Duration.seconds(10),
      logGroup,
      environment: {
        DEVICES_TABLE: this.devices.tableName,
        MAC_INDEX_TABLE: this.macIndex.tableName,
        CHALLENGES_TABLE: this.challenges.tableName,
        DEFAULT_IOT_ENDPOINT: props.defaultAws.iotEndpoint,
        DEFAULT_CREDENTIALS_ENDPOINT: props.defaultAws.credentialsEndpoint,
        DEFAULT_ROLE_ALIAS: props.defaultAws.roleAlias,
        // Faster cold starts for a short-lived request handler.
        JAVA_TOOL_OPTIONS: '-XX:+TieredCompilation -XX:TieredStopAtLevel=1',
      },
    });
    this.grantDeviceApi();

    this.adminApi = new Function(this, 'AdminApi', {
      description:
        'Helios bootstrap service: admin API (RegisterDevice, GetDevice, ...)',
      runtime: Runtime.JAVA_25,
      architecture: Architecture.ARM_64,
      handler: ADMIN_API_HANDLER,
      code: props.adminApiCode,
      memorySize: 1024,
      timeout: Duration.seconds(30),
      // Its own log group: the admin audit log, with the caller of each call.
      logGroup: new LogGroup(this, 'AdminApiLogs', {
        retention: RetentionDays.ONE_MONTH,
      }),
      environment: {
        DEVICES_TABLE: this.devices.tableName,
        MAC_INDEX_TABLE: this.macIndex.tableName,
        // DeleteDevice deletes the device's location history (LLD 17), from
        // the LocationHistory stack's table, by name.
        LOCATION_TABLE: LOCATION_TABLE_NAME,
        JAVA_TOOL_OPTIONS: '-XX:+TieredCompilation -XX:TieredStopAtLevel=1',
      },
    });
    this.grantAdminApi();

    this.controlAuditLog = new LogGroup(this, 'ControlApiLogs', {
      retention: RetentionDays.ONE_MONTH,
    });
    this.controlApi = new Function(this, 'ControlApi', {
      description:
        'Helios control API: devices and their streams (ListDevices, StartStream, ...)',
      runtime: Runtime.JAVA_25,
      architecture: Architecture.ARM_64,
      handler: CONTROL_API_HANDLER,
      code: props.controlApiCode,
      memorySize: 1024,
      timeout: Duration.seconds(15),
      // Its own log group: the control audit log, with the caller of each
      // call and every destination change.
      logGroup: this.controlAuditLog,
      environment: {
        DEVICES_TABLE: this.devices.tableName,
        SETTINGS_TABLE: this.controlSettings.tableName,
        // ListStreamSessions and GetStreamMetrics (LLD 15), from the
        // StreamMetrics stack's table, by name.
        METRICS_TABLE: METRICS_TABLE_NAME,
        // ListDeviceLocations (LLD 17), from the LocationHistory stack's
        // table, by name.
        LOCATION_TABLE: LOCATION_TABLE_NAME,
        IOT_DATA_ENDPOINT: props.defaultAws.iotEndpoint,
        // For the Helios commands' and things' ARNs.
        IOT_ARN_PREFIX: `arn:${this.partition}:iot:${this.region}:${this.account}`,
        TEAM_ACCESS_MODE,
        ADMIN_TEAM_ID: StringParameter.fromStringParameterAttributes(
          this,
          'AdminTeam',
          {parameterName: ADMIN_TEAM_PARAMETER},
        ).stringValue,
        JAVA_TOOL_OPTIONS: '-XX:+TieredCompilation -XX:TieredStopAtLevel=1',
      },
    });
    for (const [module, name] of IOT_COMMANDS) {
      new CfnCommand(this, `Command-${commandId(module, name)}`, {
        commandId: commandId(module, name),
        namespace: 'AWS-IoT',
        displayName: `Helios ${module}.${name}`,
        description: `Helios's ${module}.${name} command, sent by the control API.`,
        payloadTemplate: payloadTemplate(module, name),
        preprocessor: {awsJsonSubstitution: {outputFormat: 'JSON'}},
        mandatoryParameters: [
          {
            name: 'args',
            type: 'STRING',
            description: "The command's arguments: base64 of their JSON.",
          },
        ],
      });
    }
    this.grantControlApi();

    this.presence = new Function(this, 'Presence', {
      description:
        'Helios presence: records whether each device is connected to AWS IoT',
      runtime: Runtime.JAVA_25,
      architecture: Architecture.ARM_64,
      handler: PRESENCE_HANDLER,
      code: props.controlApiCode,
      memorySize: 512,
      timeout: Duration.seconds(10),
      logGroup: new LogGroup(this, 'PresenceLogs', {
        retention: RetentionDays.ONE_MONTH,
      }),
      environment: {
        DEVICES_TABLE: this.devices.tableName,
        JAVA_TOOL_OPTIONS: '-XX:+TieredCompilation -XX:TieredStopAtLevel=1',
      },
    });
    this.presenceRule = new CfnTopicRule(this, 'PresenceRule', {
      topicRulePayload: {
        description: "Sends AWS IoT's lifecycle events to the presence Lambda",
        sql: PRESENCE_RULE_SQL,
        awsIotSqlVersion: '2016-03-23',
        ruleDisabled: false,
        actions: [{lambda: {functionArn: this.presence.functionArn}}],
      },
    });
    // Only this rule may invoke it.
    this.presence.addPermission('PresenceRuleInvoke', {
      principal: new ServicePrincipal('iot.amazonaws.com'),
      sourceArn: this.presenceRule.attrArn,
      sourceAccount: this.account,
    });
    this.grantPresence();

    this.api = new RestApi(this, 'Api', {
      restApiName: 'helios-bootstrap',
      description: 'Helios bootstrap service (Bootstrap API)',
      // Dual-stack (IPv4 and IPv6) on the same execute-api name (LLD 3,
      // section 3.1). Helios connects with Happy Eyeballs from 0.10.0, so a
      // board on a network with broken IPv6 still reaches it over IPv4.
      endpointConfiguration: {
        types: [EndpointType.REGIONAL],
        ipAddressType: IpAddressType.DUAL_STACK,
      },
      // No account-wide API Gateway logging role: that setting is shared
      // with the account's other APIs. The Lambda logs every call.
      cloudWatchRole: false,
      deployOptions: {
        stageName: BOOTSTRAP_STAGE,
        throttlingRateLimit: THROTTLE_RATE_PER_SECOND,
        throttlingBurstLimit: THROTTLE_BURST,
      },
    });
    const integration = new LambdaIntegration(this.deviceApi, {
      allowTestInvoke: false,
    });
    // Device routes have no authorizer: before it has the PIN, a device has
    // no credential to present (Bootstrap API, section 3).
    const bootstrap = this.api.root
      .addResource('v1')
      .addResource('device')
      .addResource('bootstrap');
    bootstrap.addMethod('POST', integration);
    bootstrap.addResource('challenge').addMethod('POST', integration);

    // Admin routes need a SigV4 signature from an IAM principal allowed to
    // call them (Bootstrap API, section 4).
    const admin = new LambdaIntegration(this.adminApi, {
      allowTestInvoke: false,
    });
    const iam = {authorizationType: AuthorizationType.IAM};
    // The egress echo (LLD 3, section 3.1): the address API Gateway sees a
    // device's request come from, so Helios learns each uplink's public
    // address. IAM-signed, and only the device role may call it
    // (grantEgress). A mock integration: API Gateway answers itself, from
    // the TCP connection it terminated, so nothing runs and no header a
    // caller sends can change the answer.
    this.api.root
      .getResource('v1')!
      .getResource('device')!
      .addResource('egress')
      .addMethod(
        'GET',
        new MockIntegration({
          passthroughBehavior: PassthroughBehavior.NEVER,
          requestTemplates: {'application/json': '{"statusCode": 200}'},
          integrationResponses: [
            {
              statusCode: '200',
              responseTemplates: {
                'application/json': EGRESS_RESPONSE_TEMPLATE,
              },
            },
          ],
        }),
        {...iam, methodResponses: [{statusCode: '200'}]},
      );

    const devices = this.api.root
      .getResource('v1')!
      .addResource('admin')
      .addResource('devices');
    devices.addMethod('POST', admin, iam);
    const device = devices.addResource('{deviceId}');
    device.addMethod('GET', admin, iam);
    device.addMethod('DELETE', admin, iam);
    device.addMethod('PATCH', admin, iam);
    device.addResource('status').addMethod('PUT', admin, iam);
    device.addResource('access').addMethod('PUT', admin, iam);
    device.addResource('pin').addMethod('PUT', admin, iam);
    device.addResource('challenge-key').addMethod('PUT', admin, iam);

    // Control routes (HLD section 7.3): SigV4 too; callers assume
    // helios-operator (grantControl).
    // One invoke permission for all the control routes, not one a method: the
    // Lambda's resource policy is capped at 20 KB, and the token API's routes
    // share it. So the integration gets a reference that adds no permissions.
    const control = new LambdaIntegration(
      Function.fromFunctionAttributes(this, 'ControlApiIntegration', {
        functionArn: this.controlApi.functionArn,
        // Not "same environment": a reference that may not add permissions.
        sameEnvironment: false,
        skipPermissions: true,
      }),
      {allowTestInvoke: false},
    );
    this.controlApi.addPermission('ControlRestApiInvoke', {
      principal: new ServicePrincipal('apigateway.amazonaws.com'),
      // Any stage and method, the /v1/control/ routes only.
      sourceArn: this.api.arnForExecuteApi('*', '/v1/control/*', '*'),
    });
    const controlDevices = this.api.root
      .getResource('v1')!
      .addResource('control')
      .addResource('devices');
    controlDevices.addMethod('GET', control, iam);
    const controlDevice = controlDevices.addResource('{deviceId}');
    controlDevice.addMethod('GET', control, iam);
    const controlName = controlDevice.addResource('name');
    controlName.addMethod('PUT', control, iam);
    controlName.addMethod('DELETE', control, iam);
    controlDevice.addResource('inputs').addMethod('GET', control, iam);
    controlDevice.addResource('profiles').addMethod('GET', control, iam);
    controlDevice.addResource('location').addMethod('GET', control, iam);
    controlDevice.addResource('locations').addMethod('GET', control, iam);
    controlDevice.addResource('uplinks').addMethod('GET', control, iam);
    const shaping = controlDevice.addResource('shaping');
    for (const method of ['GET', 'PUT', 'DELETE']) {
      shaping.addMethod(method, control, iam);
    }
    controlDevice.addResource('reboot').addMethod('POST', control, iam);
    controlDevice.addResource('power-off').addMethod('POST', control, iam);
    const wifiNetworks = controlDevice
      .addResource('wifi')
      .addResource('networks');
    for (const method of ['GET', 'PUT', 'DELETE']) {
      wifiNetworks.addMethod(method, control, iam);
    }
    const streams = controlDevice.addResource('streams');
    streams.addMethod('GET', control, iam);
    const stream = streams.addResource('{streamId}');
    stream.addMethod('GET', control, iam);
    stream.addMethod('PATCH', control, iam);
    stream.addResource('start').addMethod('POST', control, iam);
    stream.addResource('stop').addMethod('POST', control, iam);
    stream.addResource('destination').addMethod('PUT', control, iam);
    stream.addResource('status').addMethod('GET', control, iam);
    stream.addResource('sessions').addMethod('GET', control, iam);
    stream.addResource('metrics').addMethod('GET', control, iam);
    const cameras = controlDevice.addResource('cameras');
    cameras.addMethod('GET', control, iam);
    const camera = cameras.addResource('{cameraId}');
    camera.addMethod('PUT', control, iam);
    camera.addMethod('DELETE', control, iam);
    camera.addResource('home').addMethod('POST', control, iam);
    const preset = camera.addResource('presets').addResource('{preset}');
    preset.addResource('recall').addMethod('POST', control, iam);
    preset.addResource('save').addMethod('POST', control, iam);

    this.bootstrapUrl = `${this.api.url}v1`;

    // The same control routes for the console, with access tokens instead of
    // SigV4. Here, beside the Lambda, so the two nested stacks don't
    // reference each other.
    this.controlTokenApi = new ControlTokenApi(this, 'ControlTokenApi', {
      handler: this.controlApi,
      issuer: props.controlTokens.issuer,
      allowedOrigins: props.controlTokens.allowedOrigins,
      throttle: {rate: THROTTLE_RATE_PER_SECOND, burst: THROTTLE_BURST},
    });
  }

  /**
   * Lets {@code grantee} call the admin routes provisioning needs
   * (RegisterDevice, GetDevice, UpdateDevice, SetDevicePin and
   * PutChallengeKey), and no others.
   */
  grantProvisioning(grantee: IGrantable): Grant {
    return Grant.addToPrincipal({
      grantee,
      actions: ['execute-api:Invoke'],
      resourceArns: PROVISIONING_ROUTES.map(([method, path]) =>
        this.api.arnForExecuteApi(method, path, BOOTSTRAP_STAGE),
      ),
    });
  }

  /**
   * Lets {@code grantee} (the device role) call the egress echo, and
   * nothing else here.
   */
  grantEgress(grantee: IGrantable): Grant {
    return Grant.addToPrincipal({
      grantee,
      actions: ['execute-api:Invoke'],
      resourceArns: [
        this.api.arnForExecuteApi('GET', '/v1/device/egress', BOOTSTRAP_STAGE),
      ],
    });
  }

  /**
   * Lets {@code grantee} read the control audit log (its log group only), to
   * check who changed what. Read-only: no deletes, no other log groups.
   */
  grantAuditRead(grantee: IGrantable): Grant {
    return this.controlAuditLog.grant(
      grantee,
      'logs:DescribeLogStreams',
      'logs:FilterLogEvents',
      'logs:GetLogEvents',
    );
  }

  /** Lets {@code grantee} call every control route, and nothing else here. */
  grantControl(grantee: IGrantable): Grant {
    return Grant.addToPrincipal({
      grantee,
      actions: ['execute-api:Invoke'],
      resourceArns: [
        this.api.arnForExecuteApi('*', '/v1/control/*', BOOTSTRAP_STAGE),
      ],
    });
  }

  /**
   * Only what DevicePresence does: find a device by its thing name, and
   * write only its `presence`, never anything else of its record.
   */
  private grantPresence(): void {
    for (const statement of [
      new PolicyStatement({
        actions: ['dynamodb:Query'],
        resources: [`${this.devices.tableArn}/index/thingName`],
      }),
      new PolicyStatement({
        actions: ['dynamodb:UpdateItem'],
        resources: [this.devices.tableArn],
        conditions: {
          'ForAllValues:StringEquals': {
            'dynamodb:Attributes': ['deviceId', 'presence'],
          },
          StringEqualsIfExists: {'dynamodb:ReturnValues': 'NONE'},
        },
      }),
    ]) {
      this.presence.addToRolePolicy(statement);
    }
  }

  /**
   * Only what ControlService does: read device records (never write them),
   * read stream metrics sessions and windows, read the `gps`, `helios`, `net` and `stream` shadows, write the `stream` shadow,
   * and start and read executions of the Helios commands.
   */
  private grantControlApi(): void {
    const shadows = (names: ReadonlyArray<string>) =>
      names.map(name =>
        this.formatArn({
          service: 'iot',
          resource: 'thing',
          resourceName: `*/${name}`,
        }),
      );
    for (const statement of [
      new PolicyStatement({
        actions: ['dynamodb:GetItem', 'dynamodb:Scan'],
        resources: [this.devices.tableArn],
      }),
      // SetDeviceName and DeleteDeviceName: only a device's name and
      // updatedAt, never its PIN or anything else, and nothing read back.
      new PolicyStatement({
        actions: ['dynamodb:UpdateItem'],
        resources: [this.devices.tableArn],
        conditions: {
          'ForAllValues:StringEquals': {
            'dynamodb:Attributes': ['deviceId', 'name', 'updatedAt'],
          },
          StringEqualsIfExists: {'dynamodb:ReturnValues': 'NONE'},
        },
      }),
      new PolicyStatement({
        actions: [
          'dynamodb:GetItem',
          'dynamodb:PutItem',
          'dynamodb:DeleteItem',
          'dynamodb:Query',
        ],
        resources: [this.controlSettings.tableArn],
      }),
      // ListStreamSessions and GetStreamMetrics: read only.
      new PolicyStatement({
        actions: ['dynamodb:GetItem', 'dynamodb:Query'],
        resources: [
          this.formatArn({
            service: 'dynamodb',
            resource: 'table',
            resourceName: METRICS_TABLE_NAME,
          }),
        ],
      }),
      // ListDeviceLocations, and GetDeviceLocation's latest network lookup
      // (LLD 18): read only.
      new PolicyStatement({
        actions: ['dynamodb:GetItem', 'dynamodb:Query'],
        resources: [
          this.formatArn({
            service: 'dynamodb',
            resource: 'table',
            resourceName: LOCATION_TABLE_NAME,
          }),
        ],
      }),
      new PolicyStatement({
        actions: ['iot:GetThingShadow'],
        resources: shadows(CONTROL_READ_SHADOWS),
      }),
      new PolicyStatement({
        actions: ['iot:StartCommandExecution', 'iot:GetCommandExecution'],
        resources: [
          ...IOT_COMMANDS.map(([module, name]) =>
            this.formatArn({
              service: 'iot',
              resource: 'command',
              resourceName: commandId(module, name),
            }),
          ),
          this.formatArn({
            service: 'iot',
            resource: 'thing',
            resourceName: '*',
          }),
        ],
      }),
    ]) {
      this.controlApi.addToRolePolicy(statement);
    }
  }

  /** Only the DynamoDB calls AdminStore and LocationHistoryPurge make. */
  private grantAdminApi(): void {
    for (const statement of [
      new PolicyStatement({
        actions: [
          'dynamodb:GetItem',
          'dynamodb:PutItem',
          'dynamodb:UpdateItem',
          'dynamodb:DeleteItem',
        ],
        resources: [this.devices.tableArn],
      }),
      new PolicyStatement({
        actions: ['dynamodb:Query'],
        resources: [`${this.devices.tableArn}/index/thingName`],
      }),
      new PolicyStatement({
        actions: ['dynamodb:PutItem', 'dynamodb:DeleteItem'],
        resources: [this.macIndex.tableArn],
      }),
      // DeleteDevice: find the device's fixes by key and delete them.
      new PolicyStatement({
        actions: ['dynamodb:Query', 'dynamodb:BatchWriteItem'],
        resources: [
          this.formatArn({
            service: 'dynamodb',
            resource: 'table',
            resourceName: LOCATION_TABLE_NAME,
          }),
        ],
      }),
    ]) {
      this.adminApi.addToRolePolicy(statement);
    }
  }

  /** Only the DynamoDB calls DeviceStore makes. */
  private grantDeviceApi(): void {
    for (const statement of [
      new PolicyStatement({
        actions: ['dynamodb:BatchGetItem'],
        resources: [this.macIndex.tableArn],
      }),
      new PolicyStatement({
        actions: ['dynamodb:GetItem'],
        resources: [this.devices.tableArn],
      }),
      // Recording lastSeen is the only write to a device record, so the
      // function can't change PINs or anything else.
      new PolicyStatement({
        actions: ['dynamodb:UpdateItem'],
        resources: [this.devices.tableArn],
        conditions: {
          'ForAllValues:StringEquals': {
            'dynamodb:Attributes': ['deviceId', 'lastSeen'],
          },
        },
      }),
      new PolicyStatement({
        actions: ['dynamodb:PutItem', 'dynamodb:UpdateItem'],
        resources: [this.challenges.tableArn],
      }),
    ]) {
      this.deviceApi.addToRolePolicy(statement);
    }
  }
}

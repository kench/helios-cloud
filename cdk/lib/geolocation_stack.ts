/**
 * @fileoverview Geolocation (LLD 18, section 5.2): each `gps.network_scan`
 * event (the Wi-Fi access points and Bluetooth beacons a device hears, sent
 * while it has no good GPS fix) goes from AWS IoT through a topic rule to an
 * SQS queue; a Java Lambda looks it up with BeaconDB (every fallback off) and
 * stores the answer in the location history's table: a found position as a
 * `network` row, and the latest lookup for GetDeviceLocation. The only alarm
 * watches the dead-letter queue, with no actions yet. Scans and positions are
 * never logged.
 */

import {Duration, NestedStack, RemovalPolicy} from 'aws-cdk-lib';
import type {NestedStackProps} from 'aws-cdk-lib';
import {
  Alarm,
  ComparisonOperator,
  TreatMissingData,
} from 'aws-cdk-lib/aws-cloudwatch';
import type {ITableV2} from 'aws-cdk-lib/aws-dynamodb';
import {PolicyStatement, Role, ServicePrincipal} from 'aws-cdk-lib/aws-iam';
import {CfnTopicRule} from 'aws-cdk-lib/aws-iot';
import {Architecture, Function, Runtime} from 'aws-cdk-lib/aws-lambda';
import type {Code} from 'aws-cdk-lib/aws-lambda';
import {SqsEventSource} from 'aws-cdk-lib/aws-lambda-event-sources';
import {LogGroup, RetentionDays} from 'aws-cdk-lib/aws-logs';
import {Queue, QueueEncryption} from 'aws-cdk-lib/aws-sqs';
import type {Construct} from 'constructs';

/** The geolocation Lambda's handler (lambda/geolocation). */
export const GEOLOCATION_HANDLER =
  'tv.kenley.helios.cloud.geolocation.GeolocationHandler::handleRequest';

/**
 * Every device's `gps.network_scan` events (helios-contract v0.23.0), with the
 * thing from the event's topic: a device's policy lets it publish only on its
 * own topics.
 */
export const GEOLOCATION_RULE_SQL =
  "SELECT *, topic(2) AS topic_thing, timestamp() AS received_at FROM 'helios/+/evt/gps' WHERE type = 'gps.network_scan'";

/** Where the rule logs messages it couldn't put on the queue. */
export const RULE_ERRORS_LOG_GROUP = '/helios/iot-rules/geolocation-errors';

/**
 * The Lambda's timeout: each scan may wait up to 10 s for BeaconDB, and a
 * batch holds at most five.
 */
export const LAMBDA_TIMEOUT = Duration.seconds(60);

/** Settings for {@link GeolocationStack}. */
export interface GeolocationStackProps extends NestedStackProps {
  /** The geolocation Lambda's package (`gradlew :geolocation:lambdaZip`). */
  readonly code: Code;
  /** The bootstrap service's devices table: scans from other things are dropped. */
  readonly devices: ITableV2;
  /** The location history's table, where positions and lookups go. */
  readonly locations: ITableV2;
}

/** The nested stack for geolocation from network scans. */
export class GeolocationStack extends NestedStack {
  /** The queue the rule fills. */
  readonly queue: Queue;

  /** Messages that failed 5 times. */
  readonly deadLetterQueue: Queue;

  /** The Lambda that looks scans up. */
  readonly handler: Function;

  /** The rule that puts `gps.network_scan` events on the queue. */
  readonly rule: CfnTopicRule;

  /** Messages in the dead-letter queue; no actions for now. */
  readonly deadLetterAlarm: Alarm;

  constructor(scope: Construct, id: string, props: GeolocationStackProps) {
    super(scope, id, {
      description: 'Helios geolocation: IoT rule, SQS, Lambda, BeaconDB',
      ...props,
    });

    this.deadLetterQueue = new Queue(this, 'DeadLetterQueue', {
      encryption: QueueEncryption.SQS_MANAGED,
      enforceSSL: true,
      retentionPeriod: Duration.days(14),
    });
    // Standard: at-least-once, and order isn't needed (each lookup is keyed
    // by its scan's time).
    this.queue = new Queue(this, 'Queue', {
      encryption: QueueEncryption.SQS_MANAGED,
      enforceSSL: true,
      retentionPeriod: Duration.days(4),
      // Six times the Lambda's timeout, as Lambda recommends for SQS.
      visibilityTimeout: Duration.seconds(LAMBDA_TIMEOUT.toSeconds() * 6),
      deadLetterQueue: {queue: this.deadLetterQueue, maxReceiveCount: 5},
    });

    this.handler = new Function(this, 'Geolocation', {
      description:
        "Helios geolocation: looks devices' Wi-Fi and Bluetooth scans up with BeaconDB",
      runtime: Runtime.JAVA_25,
      architecture: Architecture.ARM_64,
      handler: GEOLOCATION_HANDLER,
      code: props.code,
      memorySize: 1024,
      timeout: LAMBDA_TIMEOUT,
      // What it found or didn't (device and counts, never an address or a
      // position), and what it dropped and why.
      logGroup: new LogGroup(this, 'GeolocationLogs', {
        retention: RetentionDays.TWO_WEEKS,
      }),
      // Not in a VPC: it calls BeaconDB on the internet.
      environment: {
        DEVICES_TABLE: props.devices.tableName,
        LOCATION_TABLE: props.locations.tableName,
        JAVA_TOOL_OPTIONS: '-XX:+TieredCompilation -XX:TieredStopAtLevel=1',
      },
    });
    this.handler.addEventSource(
      new SqsEventSource(this.queue, {
        batchSize: 5,
        maxBatchingWindow: Duration.seconds(5),
        reportBatchItemFailures: true,
        // Gentle on BeaconDB, a free service.
        maxConcurrency: 2,
      }),
    );
    for (const statement of [
      // DeviceLookup: a thing's device, by the thingName index (keys only).
      new PolicyStatement({
        actions: ['dynamodb:Query'],
        resources: [`${props.devices.tableArn}/index/thingName`],
      }),
      // NetworkLocator: the device's last lookup, then a put for the
      // position and one for the lookup.
      new PolicyStatement({
        actions: ['dynamodb:GetItem', 'dynamodb:PutItem'],
        resources: [props.locations.tableArn],
      }),
    ]) {
      this.handler.addToRolePolicy(statement);
    }

    const errors = new LogGroup(this, 'RuleErrors', {
      logGroupName: RULE_ERRORS_LOG_GROUP,
      retention: RetentionDays.ONE_MONTH,
      removalPolicy: RemovalPolicy.DESTROY,
    });
    const ruleRole = new Role(this, 'RuleRole', {
      description: 'Lets GeolocationRule queue gps.network_scan events',
      assumedBy: new ServicePrincipal('iot.amazonaws.com', {
        conditions: {StringEquals: {'aws:SourceAccount': this.account}},
      }),
    });
    ruleRole.addToPolicy(
      new PolicyStatement({
        actions: ['sqs:SendMessage'],
        resources: [this.queue.queueArn],
      }),
    );
    ruleRole.addToPolicy(
      new PolicyStatement({
        actions: [
          'logs:CreateLogStream',
          'logs:DescribeLogStreams',
          'logs:PutLogEvents',
        ],
        resources: [errors.logGroupArn],
      }),
    );
    this.rule = new CfnTopicRule(this, 'GeolocationRule', {
      topicRulePayload: {
        description: "Queues devices' gps.network_scan events (LLD 18)",
        sql: GEOLOCATION_RULE_SQL,
        awsIotSqlVersion: '2016-03-23',
        ruleDisabled: false,
        actions: [
          {
            sqs: {
              queueUrl: this.queue.queueUrl,
              roleArn: ruleRole.roleArn,
              useBase64: false,
            },
          },
        ],
        errorAction: {
          cloudwatchLogs: {
            logGroupName: errors.logGroupName,
            roleArn: ruleRole.roleArn,
          },
        },
      },
    });

    this.deadLetterAlarm = new Alarm(this, 'GeolocationDlq', {
      alarmName: 'GeolocationDlq',
      alarmDescription:
        'Geolocation messages failed 5 times and are in the dead-letter queue',
      metric: this.deadLetterQueue.metricApproximateNumberOfMessagesVisible({
        period: Duration.minutes(1),
        statistic: 'Maximum',
      }),
      comparisonOperator: ComparisonOperator.GREATER_THAN_THRESHOLD,
      threshold: 0,
      evaluationPeriods: 1,
      treatMissingData: TreatMissingData.NOT_BREACHING,
    });
  }
}

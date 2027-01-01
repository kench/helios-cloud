/**
 * @fileoverview Location history (LLD 17): each 2D or 3D fix in a device's
 * accepted `gps` shadow updates goes from AWS IoT through a topic rule to an SQS
 * queue; a Java Lambda stores it in DynamoDB for 30 days, for the Control API.
 * The admin API's DeleteDevice deletes a device's history. The only alarm
 * watches the dead-letter queue, with no actions yet (as for stream metrics).
 * Positions are never logged.
 */

import {Duration, NestedStack, RemovalPolicy} from 'aws-cdk-lib';
import type {NestedStackProps} from 'aws-cdk-lib';
import {
  Alarm,
  ComparisonOperator,
  TreatMissingData,
} from 'aws-cdk-lib/aws-cloudwatch';
import {
  AttributeType,
  Billing,
  TableClass,
  TableV2,
} from 'aws-cdk-lib/aws-dynamodb';
import type {ITableV2} from 'aws-cdk-lib/aws-dynamodb';
import {PolicyStatement, Role, ServicePrincipal} from 'aws-cdk-lib/aws-iam';
import {CfnTopicRule} from 'aws-cdk-lib/aws-iot';
import {Architecture, Function, Runtime} from 'aws-cdk-lib/aws-lambda';
import type {Code} from 'aws-cdk-lib/aws-lambda';
import {SqsEventSource} from 'aws-cdk-lib/aws-lambda-event-sources';
import {LogGroup, RetentionDays} from 'aws-cdk-lib/aws-logs';
import {Queue, QueueEncryption} from 'aws-cdk-lib/aws-sqs';
import type {Construct} from 'constructs';

/** The location history Lambda's handler (lambda/location-history). */
export const LOCATION_HISTORY_HANDLER =
  'tv.kenley.helios.cloud.location.LocationHistoryHandler::handleRequest';

/**
 * Every device's accepted `gps` shadow updates that hold a 2D or 3D fix (LLD
 * 10, section 5: each is the full snapshot). `topic_thing` is the thing from
 * the shadow's topic: a device's policy lets it update only its own shadows.
 */
export const LOCATION_HISTORY_RULE_SQL =
  "SELECT state.reported.fix AS fix, state.reported.satellites.used AS satellites_used, topic(3) AS topic_thing, timestamp() AS received_at FROM '$aws/things/+/shadow/name/gps/update/accepted' WHERE state.reported.fix.mode = '2d' OR state.reported.fix.mode = '3d'";

/** Where the rule logs messages it couldn't put on the queue. */
export const RULE_ERRORS_LOG_GROUP =
  '/helios/iot-rules/location-history-errors';

/**
 * The table's name. Fixed, so the admin and Control APIs (in the bootstrap
 * stack) can be given it without a reference: this stack already refers to the
 * bootstrap stack's devices table, and nested stacks can't refer to each other
 * both ways.
 */
export const LOCATION_TABLE_NAME = 'helios-location-history';

/** The Lambda's timeout: a batch of 100 is a few seconds of DynamoDB calls. */
export const LAMBDA_TIMEOUT = Duration.seconds(30);

/** Settings for {@link LocationHistoryStack}. */
export interface LocationHistoryStackProps extends NestedStackProps {
  /** The location history Lambda's package (`gradlew :location-history:lambdaZip`). */
  readonly code: Code;
  /** The bootstrap service's devices table: fixes from other things are dropped. */
  readonly devices: ITableV2;
}

/** The nested stack for location history. */
export class LocationHistoryStack extends NestedStack {
  /** Each device's fixes (LLD 17, section 3). */
  readonly table: TableV2;

  /** The queue the rule fills. */
  readonly queue: Queue;

  /** Messages that failed 5 times. */
  readonly deadLetterQueue: Queue;

  /** The Lambda that stores fixes. */
  readonly handler: Function;

  /** The rule that puts fixes from `gps` shadow updates on the queue. */
  readonly rule: CfnTopicRule;

  /** Messages in the dead-letter queue; no actions for now. */
  readonly deadLetterAlarm: Alarm;

  constructor(scope: Construct, id: string, props: LocationHistoryStackProps) {
    super(scope, id, {
      description: 'Helios location history: IoT rule, SQS, Lambda, DynamoDB',
      ...props,
    });

    // A fix: DEVICE#<device>, T#<fix time>, 30 days from when it was
    // received, by TTL.
    this.table = new TableV2(this, 'Table', {
      tableName: LOCATION_TABLE_NAME,
      partitionKey: {name: 'pk', type: AttributeType.STRING},
      sortKey: {name: 'sk', type: AttributeType.STRING},
      tableClass: TableClass.STANDARD,
      billing: Billing.onDemand(),
      timeToLiveAttribute: 'expires_at',
      removalPolicy: RemovalPolicy.RETAIN,
    });

    this.deadLetterQueue = new Queue(this, 'DeadLetterQueue', {
      encryption: QueueEncryption.SQS_MANAGED,
      enforceSSL: true,
      retentionPeriod: Duration.days(14),
    });
    // Standard: at-least-once, and order isn't needed (each fix is keyed by
    // its time).
    this.queue = new Queue(this, 'Queue', {
      encryption: QueueEncryption.SQS_MANAGED,
      enforceSSL: true,
      retentionPeriod: Duration.days(4),
      // Six times the Lambda's timeout, as Lambda recommends for SQS.
      visibilityTimeout: Duration.seconds(LAMBDA_TIMEOUT.toSeconds() * 6),
      deadLetterQueue: {queue: this.deadLetterQueue, maxReceiveCount: 5},
    });

    this.handler = new Function(this, 'LocationHistory', {
      description:
        "Helios location history: stores the fixes in devices' gps shadow updates",
      runtime: Runtime.JAVA_25,
      architecture: Architecture.ARM_64,
      handler: LOCATION_HISTORY_HANDLER,
      code: props.code,
      memorySize: 1024,
      timeout: LAMBDA_TIMEOUT,
      // What it stored (device and fix time, never a position), and what it
      // dropped and why.
      logGroup: new LogGroup(this, 'LocationHistoryLogs', {
        retention: RetentionDays.TWO_WEEKS,
      }),
      environment: {
        DEVICES_TABLE: props.devices.tableName,
        LOCATION_TABLE: this.table.tableName,
        JAVA_TOOL_OPTIONS: '-XX:+TieredCompilation -XX:TieredStopAtLevel=1',
      },
    });
    this.handler.addEventSource(
      new SqsEventSource(this.queue, {
        batchSize: 100,
        maxBatchingWindow: Duration.seconds(10),
        reportBatchItemFailures: true,
        maxConcurrency: 2,
      }),
    );
    for (const statement of [
      // DeviceLookup: a thing's device, by the thingName index (keys only).
      new PolicyStatement({
        actions: ['dynamodb:Query'],
        resources: [`${props.devices.tableArn}/index/thingName`],
      }),
      // LocationRecorder: one put per fix.
      new PolicyStatement({
        actions: ['dynamodb:PutItem'],
        resources: [this.table.tableArn],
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
      description: 'Lets LocationHistoryRule queue gps fixes',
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
    this.rule = new CfnTopicRule(this, 'LocationHistoryRule', {
      topicRulePayload: {
        description: "Queues the fixes in devices' gps shadow updates (LLD 17)",
        sql: LOCATION_HISTORY_RULE_SQL,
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

    this.deadLetterAlarm = new Alarm(this, 'LocationHistoryDlq', {
      alarmName: 'LocationHistoryDlq',
      alarmDescription:
        'Location history messages failed 5 times and are in the dead-letter queue',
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

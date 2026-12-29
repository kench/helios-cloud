/**
 * @fileoverview Stream metrics (LLD 15, section 5): devices' `stream.metrics`
 * events, one 10 s window each, go from AWS IoT through a topic rule to an SQS
 * queue; a Java Lambda stores each window and its session's summary in
 * DynamoDB, for the Control API. No CloudWatch metrics per device or stream
 * (owner, 2026-12-28): the only alarm watches the dead-letter queue, with no
 * actions yet (its state changes reach EventBridge by default).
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

/** The stream metrics Lambda's handler (lambda/stream-metrics). */
export const STREAM_METRICS_HANDLER =
  'tv.kenley.helios.cloud.metrics.StreamMetricsHandler::handleRequest';

/**
 * Every device's `stream.metrics` events. `topic_thing` is the thing from the
 * device's own topic, which its policy ties to its certificate: the Lambda
 * trusts it, not the envelope's `thing`.
 */
export const STREAM_METRICS_RULE_SQL =
  "SELECT *, topic(2) AS topic_thing, timestamp() AS received_at FROM 'helios/+/evt/stream' WHERE type = 'stream.metrics'";

/** Where the rule logs messages it couldn't put on the queue. */
export const RULE_ERRORS_LOG_GROUP = '/helios/iot-rules/stream-metrics-errors';

/**
 * The table's name. Fixed, so the Control API (in the bootstrap stack) can be
 * given it without a reference: this stack already refers to the bootstrap
 * stack's devices table, and nested stacks can't refer to each other both
 * ways.
 */
export const METRICS_TABLE_NAME = 'helios-stream-metrics';

/** The Lambda's timeout: a batch of 100 is a few seconds of DynamoDB calls. */
export const LAMBDA_TIMEOUT = Duration.seconds(30);

/** Settings for {@link StreamMetricsStack}. */
export interface StreamMetricsStackProps extends NestedStackProps {
  /** The stream metrics Lambda's package (`gradlew :stream-metrics:lambdaZip`). */
  readonly code: Code;
  /** The bootstrap service's devices table: windows from other things are dropped. */
  readonly devices: ITableV2;
}

/** The nested stack for stream metrics. */
export class StreamMetricsStack extends NestedStack {
  /** Session summaries and windows (LLD 15, section 5.5). */
  readonly table: TableV2;

  /** The queue the rule fills. */
  readonly queue: Queue;

  /** Messages that failed 5 times. */
  readonly deadLetterQueue: Queue;

  /** The Lambda that stores windows and emits their metrics. */
  readonly handler: Function;

  /** The rule that puts `stream.metrics` events on the queue. */
  readonly rule: CfnTopicRule;

  /** Messages in the dead-letter queue; no actions for now. */
  readonly deadLetterAlarm: Alarm;

  constructor(scope: Construct, id: string, props: StreamMetricsStackProps) {
    super(scope, id, {
      description: 'Helios stream metrics: IoT rule, SQS, Lambda, DynamoDB',
      ...props,
    });

    // Session summary: DEVICE#<device>#STREAM#<stream>, SESSION#<ulid>, 28
    // days. Window: SESSION#<ulid>, W#<seq>, 14 days. Both expire by TTL.
    this.table = new TableV2(this, 'Table', {
      tableName: METRICS_TABLE_NAME,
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
    // Standard: at-least-once, and order isn't needed (the Lambda takes
    // windows in any order).
    this.queue = new Queue(this, 'Queue', {
      encryption: QueueEncryption.SQS_MANAGED,
      enforceSSL: true,
      retentionPeriod: Duration.days(4),
      // Six times the Lambda's timeout, as Lambda recommends for SQS.
      visibilityTimeout: Duration.seconds(LAMBDA_TIMEOUT.toSeconds() * 6),
      deadLetterQueue: {queue: this.deadLetterQueue, maxReceiveCount: 5},
    });

    this.handler = new Function(this, 'StreamMetrics', {
      description:
        'Helios stream metrics: stores stream.metrics windows and emits their CloudWatch metrics',
      runtime: Runtime.JAVA_25,
      architecture: Architecture.ARM_64,
      handler: STREAM_METRICS_HANDLER,
      code: props.code,
      memorySize: 1024,
      timeout: LAMBDA_TIMEOUT,
      // What it stored, and what it dropped and why.
      logGroup: new LogGroup(this, 'StreamMetricsLogs', {
        retention: RetentionDays.TWO_WEEKS,
      }),
      environment: {
        DEVICES_TABLE: props.devices.tableName,
        METRICS_TABLE: this.table.tableName,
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
      // MetricsStore: read a summary, and put windows and summaries in one
      // transaction (TransactWriteItems needs PutItem on the table).
      new PolicyStatement({
        actions: ['dynamodb:GetItem', 'dynamodb:PutItem'],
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
      description: 'Lets StreamMetricsRule queue stream.metrics events',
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
    this.rule = new CfnTopicRule(this, 'StreamMetricsRule', {
      topicRulePayload: {
        description: "Queues devices' stream.metrics events (LLD 15)",
        sql: STREAM_METRICS_RULE_SQL,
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

    this.deadLetterAlarm = new Alarm(this, 'StreamMetricsDlq', {
      alarmName: 'StreamMetricsDlq',
      alarmDescription:
        'stream.metrics messages failed 5 times and are in the dead-letter queue',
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

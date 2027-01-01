import {Match, Template} from 'aws-cdk-lib/assertions';

import {
  GEOLOCATION_HANDLER,
  GEOLOCATION_RULE_SQL,
  RULE_ERRORS_LOG_GROUP,
} from '../lib/geolocation_stack';
import {ACCOUNT, resolveArns, testStack} from './test_stack';

function synthesize(): Template {
  return Template.fromStack(testStack().geolocation);
}

/** The logical ID of the only resource of `type` whose ID starts with `prefix`. */
function idOf(template: Template, type: string, prefix: string): string {
  const ids = Object.keys(template.findResources(type)).filter(id =>
    id.startsWith(prefix),
  );
  expect(ids).toHaveLength(1);
  return ids[0];
}

/** The statements of the policy on the role whose logical ID starts with `id`. */
function statementsOf(template: Template, id: string): unknown {
  const policies = Object.values(
    template.findResources('AWS::IAM::Policy'),
  ).filter(policy => policy['Properties']['Roles'][0]['Ref'].startsWith(id));
  expect(policies).toHaveLength(1);
  return resolveArns(policies[0]['Properties']['PolicyDocument']['Statement']);
}

describe('GeolocationStack', () => {
  it("queues every device's gps.network_scan events, with an error log", () => {
    const template = synthesize();
    expect(GEOLOCATION_RULE_SQL).toBe(
      "SELECT *, topic(2) AS topic_thing, timestamp() AS received_at FROM 'helios/+/evt/gps' WHERE type = 'gps.network_scan'",
    );
    // It keeps no table of its own: positions go in the location history's.
    template.resourceCountIs('AWS::DynamoDB::GlobalTable', 0);
    const queue = idOf(template, 'AWS::SQS::Queue', 'Queue');
    const role = idOf(template, 'AWS::IAM::Role', 'RuleRole');
    template.hasResourceProperties('AWS::IoT::TopicRule', {
      TopicRulePayload: {
        Sql: GEOLOCATION_RULE_SQL,
        AwsIotSqlVersion: '2016-03-23',
        RuleDisabled: false,
        Actions: [
          {
            Sqs: {
              QueueUrl: {Ref: queue},
              RoleArn: {'Fn::GetAtt': [role, 'Arn']},
              UseBase64: false,
            },
          },
        ],
        ErrorAction: {
          CloudwatchLogs: {
            LogGroupName: {Ref: Match.stringLikeRegexp('^RuleErrors')},
            RoleArn: {'Fn::GetAtt': [role, 'Arn']},
          },
        },
      },
    });
    template.hasResourceProperties('AWS::Logs::LogGroup', {
      LogGroupName: RULE_ERRORS_LOG_GROUP,
      RetentionInDays: 30,
    });
  });

  it("gives the rule's role only the queue and its error log", () => {
    const template = synthesize();
    template.hasResourceProperties('AWS::IAM::Role', {
      AssumeRolePolicyDocument: {
        Statement: [
          {
            Action: 'sts:AssumeRole',
            Effect: 'Allow',
            Principal: {Service: 'iot.amazonaws.com'},
            Condition: {StringEquals: {'aws:SourceAccount': ACCOUNT}},
          },
        ],
      },
    });
    expect(statementsOf(template, 'RuleRole')).toEqual([
      {
        Action: 'sqs:SendMessage',
        Effect: 'Allow',
        Resource: {
          'Fn::GetAtt': [idOf(template, 'AWS::SQS::Queue', 'Queue'), 'Arn'],
        },
      },
      {
        Action: [
          'logs:CreateLogStream',
          'logs:DescribeLogStreams',
          'logs:PutLogEvents',
        ],
        Effect: 'Allow',
        Resource: {
          'Fn::GetAtt': [
            idOf(template, 'AWS::Logs::LogGroup', 'RuleErrors'),
            'Arn',
          ],
        },
      },
    ]);
  });

  it('encrypts the queue, keeps messages 4 days and moves them to a 14-day DLQ after 5 receives', () => {
    const template = synthesize();
    const dlq = idOf(template, 'AWS::SQS::Queue', 'DeadLetterQueue');
    template.hasResourceProperties('AWS::SQS::Queue', {
      SqsManagedSseEnabled: true,
      MessageRetentionPeriod: 4 * 24 * 3600,
      // 6 times the Lambda's 60 s.
      VisibilityTimeout: 360,
      RedrivePolicy: {
        deadLetterTargetArn: {'Fn::GetAtt': [dlq, 'Arn']},
        maxReceiveCount: 5,
      },
    });
    const resources = template.toJSON()['Resources'];
    expect(resources[dlq]['Properties']).toEqual({
      MessageRetentionPeriod: 14 * 24 * 3600,
      SqsManagedSseEnabled: true,
    });
  });

  it('runs the Lambda on java25 arm64, outside a VPC, from the queue in small batches with partial failures', () => {
    const template = synthesize();
    template.hasResourceProperties('AWS::Lambda::Function', {
      Handler: GEOLOCATION_HANDLER,
      Runtime: 'java25',
      Architectures: ['arm64'],
      MemorySize: 1024,
      Timeout: 60,
      VpcConfig: Match.absent(),
      Environment: {
        Variables: {
          DEVICES_TABLE: Match.anyValue(),
          LOCATION_TABLE: Match.anyValue(),
          JAVA_TOOL_OPTIONS: Match.anyValue(),
        },
      },
    });
    const env = Object.values(
      template.findResources('AWS::Lambda::Function', {
        Properties: {Handler: GEOLOCATION_HANDLER},
      }),
    )[0]['Properties']['Environment']['Variables'];
    expect(env['GEOLOCATE_URL']).toBeUndefined();
    template.hasResourceProperties('AWS::Lambda::EventSourceMapping', {
      EventSourceArn: {
        'Fn::GetAtt': [idOf(template, 'AWS::SQS::Queue', 'Queue'), 'Arn'],
      },
      BatchSize: 5,
      MaximumBatchingWindowInSeconds: 5,
      FunctionResponseTypes: ['ReportBatchItemFailures'],
      ScalingConfig: {MaximumConcurrency: 2},
    });
    template.hasResourceProperties('AWS::Logs::LogGroup', {
      RetentionInDays: 14,
    });
  });

  it('lets the Lambda find devices, consume the queue and read and write the location table, nothing more', () => {
    const template = synthesize();
    const queue = idOf(template, 'AWS::SQS::Queue', 'Queue');
    const statements = statementsOf(
      template,
      'GeolocationServiceRole',
    ) as unknown[];
    expect(statements).toHaveLength(3);
    expect(statements[0]).toEqual({
      Action: [
        'sqs:ReceiveMessage',
        'sqs:ChangeMessageVisibility',
        'sqs:GetQueueUrl',
        'sqs:DeleteMessage',
        'sqs:GetQueueAttributes',
      ],
      Effect: 'Allow',
      Resource: {'Fn::GetAtt': [queue, 'Arn']},
    });
    expect(statements[1]).toEqual({
      Action: 'dynamodb:Query',
      Effect: 'Allow',
      Resource: expect.anything(),
    });
    expect(
      JSON.stringify((statements[1] as {Resource: unknown}).Resource),
    ).toContain('/index/thingName');
    expect(statements[2]).toEqual({
      Action: ['dynamodb:GetItem', 'dynamodb:PutItem'],
      Effect: 'Allow',
      Resource: expect.anything(),
    });
    expect(JSON.stringify(statements)).not.toContain('dynamodb:Query"]');
  });

  it('alarms when the dead-letter queue has any message', () => {
    const template = synthesize();
    template.hasResourceProperties('AWS::CloudWatch::Alarm', {
      AlarmName: 'GeolocationDlq',
      Namespace: 'AWS/SQS',
      MetricName: 'ApproximateNumberOfMessagesVisible',
      Dimensions: [
        {
          Name: 'QueueName',
          Value: {
            'Fn::GetAtt': [
              idOf(template, 'AWS::SQS::Queue', 'DeadLetterQueue'),
              'QueueName',
            ],
          },
        },
      ],
      ComparisonOperator: 'GreaterThanThreshold',
      Threshold: 0,
      EvaluationPeriods: 1,
      AlarmActions: Match.absent(),
    });
  });

  it('has no custom metrics: no other alarm, no dashboard', () => {
    const template = synthesize();
    template.resourceCountIs('AWS::CloudWatch::Alarm', 1);
    template.resourceCountIs('AWS::CloudWatch::Dashboard', 0);
    const alarms = JSON.stringify(
      template.findResources('AWS::CloudWatch::Alarm'),
    );
    expect(alarms).not.toContain('SELECT');
    // The Lambda doesn't call PutMetricData either.
    expect(
      JSON.stringify(template.findResources('AWS::IAM::Policy')),
    ).not.toContain('cloudwatch:');
  });
});

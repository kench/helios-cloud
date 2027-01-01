import {Match, Template} from 'aws-cdk-lib/assertions';

import {
  LOCATION_HISTORY_HANDLER,
  LOCATION_HISTORY_RULE_SQL,
  LOCATION_TABLE_NAME,
  RULE_ERRORS_LOG_GROUP,
} from '../lib/location_history_stack';
import {ACCOUNT, resolveArns, testStack} from './test_stack';

function synthesize(): Template {
  return Template.fromStack(testStack().locationHistory);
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

describe('LocationHistoryStack', () => {
  it('keeps fixes in an on-demand Standard table with TTL, retained, no PITR', () => {
    const template = synthesize();
    template.resourceCountIs('AWS::DynamoDB::GlobalTable', 1);
    template.hasResourceProperties('AWS::DynamoDB::GlobalTable', {
      TableName: LOCATION_TABLE_NAME,
      KeySchema: [
        {AttributeName: 'pk', KeyType: 'HASH'},
        {AttributeName: 'sk', KeyType: 'RANGE'},
      ],
      BillingMode: 'PAY_PER_REQUEST',
      TimeToLiveSpecification: {AttributeName: 'expires_at', Enabled: true},
      Replicas: [
        Match.objectLike({
          TableClass: 'STANDARD',
          PointInTimeRecoverySpecification: Match.absent(),
        }),
      ],
    });
    const table =
      template.toJSON()['Resources'][
        idOf(template, 'AWS::DynamoDB::GlobalTable', 'Table')
      ];
    expect(table['DeletionPolicy']).toBe('Retain');
  });

  it("queues the 2d and 3d fixes from every device's gps shadow updates, with an error log", () => {
    const template = synthesize();
    expect(LOCATION_HISTORY_RULE_SQL).toBe(
      "SELECT state.reported.fix AS fix, state.reported.satellites.used AS satellites_used, topic(3) AS topic_thing, timestamp() AS received_at FROM '$aws/things/+/shadow/name/gps/update/accepted' WHERE state.reported.fix.mode = '2d' OR state.reported.fix.mode = '3d'",
    );
    const queue = idOf(template, 'AWS::SQS::Queue', 'Queue');
    const role = idOf(template, 'AWS::IAM::Role', 'RuleRole');
    template.hasResourceProperties('AWS::IoT::TopicRule', {
      TopicRulePayload: {
        Sql: LOCATION_HISTORY_RULE_SQL,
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
      // 6 times the Lambda's 30 s.
      VisibilityTimeout: 180,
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

  it('runs the Lambda on java25 arm64, from the queue in batches with partial failures', () => {
    const template = synthesize();
    template.hasResourceProperties('AWS::Lambda::Function', {
      Handler: LOCATION_HISTORY_HANDLER,
      Runtime: 'java25',
      Architectures: ['arm64'],
      MemorySize: 1024,
      Timeout: 30,
      Environment: {
        Variables: {
          DEVICES_TABLE: Match.anyValue(),
          LOCATION_TABLE: {
            Ref: idOf(template, 'AWS::DynamoDB::GlobalTable', 'Table'),
          },
          JAVA_TOOL_OPTIONS: Match.anyValue(),
        },
      },
    });
    template.hasResourceProperties('AWS::Lambda::EventSourceMapping', {
      EventSourceArn: {
        'Fn::GetAtt': [idOf(template, 'AWS::SQS::Queue', 'Queue'), 'Arn'],
      },
      BatchSize: 100,
      MaximumBatchingWindowInSeconds: 10,
      FunctionResponseTypes: ['ReportBatchItemFailures'],
      ScalingConfig: {MaximumConcurrency: 2},
    });
    template.hasResourceProperties('AWS::Logs::LogGroup', {
      RetentionInDays: 14,
    });
  });

  it('lets the Lambda find devices, consume the queue and write the table, nothing more', () => {
    const template = synthesize();
    const queue = idOf(template, 'AWS::SQS::Queue', 'Queue');
    const table = idOf(template, 'AWS::DynamoDB::GlobalTable', 'Table');
    const statements = statementsOf(
      template,
      'LocationHistoryServiceRole',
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
      Action: 'dynamodb:PutItem',
      Effect: 'Allow',
      Resource: {'Fn::GetAtt': [table, 'Arn']},
    });
  });

  it('alarms when the dead-letter queue has any message', () => {
    const template = synthesize();
    template.hasResourceProperties('AWS::CloudWatch::Alarm', {
      AlarmName: 'LocationHistoryDlq',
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

import {Match, Template} from 'aws-cdk-lib/assertions';

import {
  ADMIN_API_HANDLER,
  ADMIN_TEAM_PARAMETER,
  BOOTSTRAP_STAGE,
  CONTROL_API_HANDLER,
  DEVICE_API_HANDLER,
  PRESENCE_HANDLER,
  PRESENCE_RULE_SQL,
  THROTTLE_BURST,
  THROTTLE_RATE_PER_SECOND,
  EGRESS_RESPONSE_TEMPLATE,
  TEAM_ACCESS_MODE,
} from '../lib/bootstrap_stack';
import {CONTROL_ROUTES} from '../lib/control_token_api';
import {DEVICE_ROLE_ALIAS_NAME} from '../lib/device_identity_stack';
import {LOCATION_TABLE_NAME} from '../lib/location_history_stack';
import {METRICS_TABLE_NAME} from '../lib/stream_metrics_stack';
import {
  ACCOUNT,
  IOT_ENDPOINTS,
  REGION,
  resolveArns,
  testStack,
} from './test_stack';

function synthesize(): Template {
  return Template.fromStack(testStack().bootstrap);
}

/** The logical ID of the only DynamoDB table keyed by `key`. */
function tableKeyedBy(template: Template, key: string): string {
  const ids = Object.entries(
    template.findResources('AWS::DynamoDB::GlobalTable', {
      Properties: {KeySchema: [{AttributeName: key, KeyType: 'HASH'}]},
    }),
  ).map(([id]) => id);
  expect(ids).toHaveLength(1);
  return ids[0];
}

/** The logical ID of the control settings table: deviceId and item. */
function controlSettingsTable(template: Template): string {
  const ids = Object.keys(
    template.findResources('AWS::DynamoDB::GlobalTable', {
      Properties: {
        KeySchema: [
          {AttributeName: 'deviceId', KeyType: 'HASH'},
          {AttributeName: 'item', KeyType: 'RANGE'},
        ],
      },
    }),
  );
  expect(ids).toHaveLength(1);
  return ids[0];
}

/** The statements of the policy on the function whose logical ID starts with `id`. */
function statementsOf(template: Template, id: string): unknown {
  const policies = Object.values(
    template.findResources('AWS::IAM::Policy'),
  ).filter(policy =>
    policy['Properties']['Roles'][0]['Ref'].startsWith(`${id}ServiceRole`),
  );
  expect(policies).toHaveLength(1);
  return policies[0]['Properties']['PolicyDocument']['Statement'];
}

describe('BootstrapStack', () => {
  it('keeps device records, the MAC index and control settings if the stack is deleted', () => {
    const template = synthesize();
    template.resourceCountIs('AWS::DynamoDB::GlobalTable', 4);
    for (const id of [
      tableKeyedBy(template, 'deviceId'),
      tableKeyedBy(template, 'mac'),
      controlSettingsTable(template),
    ]) {
      const table = template.toJSON()['Resources'][id];
      expect(table['DeletionPolicy']).toBe('Retain');
      expect(table['UpdateReplacePolicy']).toBe('Retain');
    }
    const challenges =
      template.toJSON()['Resources'][tableKeyedBy(template, 'challengeId')];
    expect(challenges['DeletionPolicy']).toBe('Delete');
  });

  it('uses the Standard class, on-demand billing and no point-in-time recovery', () => {
    const tables = Object.values(
      synthesize().findResources('AWS::DynamoDB::GlobalTable'),
    );
    expect(tables).toHaveLength(4);
    for (const table of tables) {
      expect(table['Properties']['BillingMode']).toBe('PAY_PER_REQUEST');
      for (const replica of table['Properties']['Replicas']) {
        expect(replica['TableClass']).toBe('STANDARD');
        expect(replica['PointInTimeRecoverySpecification']).toBeUndefined();
      }
    }
  });

  it('indexes devices by thing name', () => {
    synthesize().hasResourceProperties('AWS::DynamoDB::GlobalTable', {
      KeySchema: [{AttributeName: 'deviceId', KeyType: 'HASH'}],
      GlobalSecondaryIndexes: [
        {
          IndexName: 'thingName',
          KeySchema: [{AttributeName: 'thingName', KeyType: 'HASH'}],
          Projection: {ProjectionType: 'KEYS_ONLY'},
        },
      ],
    });
  });

  it('expires challenges with TTL', () => {
    synthesize().hasResourceProperties('AWS::DynamoDB::GlobalTable', {
      KeySchema: [{AttributeName: 'challengeId', KeyType: 'HASH'}],
      TimeToLiveSpecification: {AttributeName: 'expiresAt', Enabled: true},
    });
  });

  it('runs the device API on java25 on ARM64', () => {
    const template = synthesize();
    template.hasResourceProperties('AWS::Lambda::Function', {
      Runtime: 'java25',
      Architectures: ['arm64'],
      Handler: DEVICE_API_HANDLER,
      MemorySize: 1024,
      Timeout: 10,
      Environment: {
        Variables: {
          DEVICES_TABLE: {Ref: tableKeyedBy(template, 'deviceId')},
          MAC_INDEX_TABLE: {Ref: tableKeyedBy(template, 'mac')},
          CHALLENGES_TABLE: {Ref: tableKeyedBy(template, 'challengeId')},
          DEFAULT_IOT_ENDPOINT: IOT_ENDPOINTS.data,
          DEFAULT_CREDENTIALS_ENDPOINT: IOT_ENDPOINTS.credentials,
          DEFAULT_ROLE_ALIAS: DEVICE_ROLE_ALIAS_NAME,
        },
      },
    });
  });

  it('keeps the audit log for 30 days', () => {
    synthesize().hasResourceProperties('AWS::Logs::LogGroup', {
      RetentionInDays: 30,
    });
  });

  it('gives the device API only the DynamoDB calls it makes', () => {
    const template = synthesize();
    const devices = tableKeyedBy(template, 'deviceId');

    expect(statementsOf(template, 'DeviceApi')).toEqual([
      {
        Action: 'dynamodb:BatchGetItem',
        Effect: 'Allow',
        Resource: {'Fn::GetAtt': [tableKeyedBy(template, 'mac'), 'Arn']},
      },
      {
        Action: 'dynamodb:GetItem',
        Effect: 'Allow',
        Resource: {'Fn::GetAtt': [devices, 'Arn']},
      },
      {
        Action: 'dynamodb:UpdateItem',
        Condition: {
          'ForAllValues:StringEquals': {
            'dynamodb:Attributes': ['deviceId', 'lastSeen'],
          },
        },
        Effect: 'Allow',
        Resource: {'Fn::GetAtt': [devices, 'Arn']},
      },
      {
        Action: ['dynamodb:PutItem', 'dynamodb:UpdateItem'],
        Effect: 'Allow',
        Resource: {
          'Fn::GetAtt': [tableKeyedBy(template, 'challengeId'), 'Arn'],
        },
      },
    ]);
  });

  it('gives the admin API only the DynamoDB calls it makes', () => {
    const template = synthesize();
    const devices = tableKeyedBy(template, 'deviceId');

    const statements = statementsOf(template, 'AdminApi') as unknown[];
    expect(statements).toEqual([
      {
        Action: [
          'dynamodb:GetItem',
          'dynamodb:PutItem',
          'dynamodb:UpdateItem',
          'dynamodb:DeleteItem',
        ],
        Effect: 'Allow',
        Resource: {'Fn::GetAtt': [devices, 'Arn']},
      },
      {
        Action: 'dynamodb:Query',
        Effect: 'Allow',
        Resource: {
          'Fn::Join': [
            '',
            [{'Fn::GetAtt': [devices, 'Arn']}, '/index/thingName'],
          ],
        },
      },
      {
        Action: ['dynamodb:PutItem', 'dynamodb:DeleteItem'],
        Effect: 'Allow',
        Resource: {'Fn::GetAtt': [tableKeyedBy(template, 'mac'), 'Arn']},
      },
      {
        Action: ['dynamodb:Query', 'dynamodb:BatchWriteItem'],
        Effect: 'Allow',
        Resource: expect.anything(),
      },
    ]);
    // DeleteDevice's purge: the LocationHistory stack's table, by name.
    expect(resolveArns(statements[3])).toEqual({
      Action: ['dynamodb:Query', 'dynamodb:BatchWriteItem'],
      Effect: 'Allow',
      Resource: `arn:aws:dynamodb:${REGION}:${ACCOUNT}:table/${LOCATION_TABLE_NAME}`,
    });
  });

  it('runs the admin API on java25 with its own 30-day log', () => {
    const template = synthesize();
    template.hasResourceProperties('AWS::Lambda::Function', {
      Runtime: 'java25',
      Architectures: ['arm64'],
      Handler: ADMIN_API_HANDLER,
      Environment: {
        Variables: {
          DEVICES_TABLE: {Ref: tableKeyedBy(template, 'deviceId')},
          MAC_INDEX_TABLE: {Ref: tableKeyedBy(template, 'mac')},
          LOCATION_TABLE: LOCATION_TABLE_NAME,
        },
      },
    });
    // The device API's audit log, the admin and control APIs' and presence's.
    template.resourceCountIs('AWS::Logs::LogGroup', 4);
  });

  it('runs the control API on java25 with its own 30-day log', () => {
    const template = synthesize();
    template.hasResourceProperties('AWS::Lambda::Function', {
      Runtime: 'java25',
      Architectures: ['arm64'],
      Handler: CONTROL_API_HANDLER,
      Timeout: 15,
      Environment: {
        Variables: {
          DEVICES_TABLE: {Ref: tableKeyedBy(template, 'deviceId')},
          SETTINGS_TABLE: {Ref: controlSettingsTable(template)},
          METRICS_TABLE: METRICS_TABLE_NAME,
          LOCATION_TABLE: LOCATION_TABLE_NAME,
          IOT_DATA_ENDPOINT: IOT_ENDPOINTS.data,
        },
      },
    });
    const control = Object.values(
      template.findResources('AWS::Lambda::Function', {
        Properties: {Handler: CONTROL_API_HANDLER},
      }),
    )[0];
    expect(
      resolveArns(
        control['Properties']['Environment']['Variables']['IOT_ARN_PREFIX'],
      ),
    ).toBe(`arn:aws:iot:${REGION}:${ACCOUNT}`);
  });

  it("gives the control API team access's mode, and the admin team from SSM", () => {
    const template = synthesize();
    const control = Object.values(
      template.findResources('AWS::Lambda::Function', {
        Properties: {Handler: CONTROL_API_HANDLER},
      }),
    )[0];
    const variables = control['Properties']['Environment']['Variables'];
    expect(variables['TEAM_ACCESS_MODE']).toBe(TEAM_ACCESS_MODE);
    expect(['off', 'log', 'on']).toContain(TEAM_ACCESS_MODE);
    // A deploy-time parameter whose default is the SSM parameter's name: the
    // team's ID is never in the template or the repository.
    const parameter = variables['ADMIN_TEAM_ID']['Ref'];
    template.hasParameter(parameter, {
      Type: 'AWS::SSM::Parameter::Value<String>',
      Default: ADMIN_TEAM_PARAMETER,
    });
  });

  it("lets the control API read devices and shadows, change only devices' names, and run only the Helios commands", () => {
    const template = synthesize();
    const thing = `arn:aws:iot:${REGION}:${ACCOUNT}:thing`;
    const command = `arn:aws:iot:${REGION}:${ACCOUNT}:command`;
    expect(resolveArns(statementsOf(template, 'ControlApi'))).toEqual([
      {
        Action: ['dynamodb:GetItem', 'dynamodb:Scan'],
        Effect: 'Allow',
        Resource: {'Fn::GetAtt': [tableKeyedBy(template, 'deviceId'), 'Arn']},
      },
      {
        Action: 'dynamodb:UpdateItem',
        Condition: {
          'ForAllValues:StringEquals': {
            'dynamodb:Attributes': ['deviceId', 'name', 'updatedAt'],
          },
          StringEqualsIfExists: {'dynamodb:ReturnValues': 'NONE'},
        },
        Effect: 'Allow',
        Resource: {'Fn::GetAtt': [tableKeyedBy(template, 'deviceId'), 'Arn']},
      },
      {
        Action: [
          'dynamodb:GetItem',
          'dynamodb:PutItem',
          'dynamodb:DeleteItem',
          'dynamodb:Query',
        ],
        Effect: 'Allow',
        Resource: {'Fn::GetAtt': [controlSettingsTable(template), 'Arn']},
      },
      {
        Action: ['dynamodb:GetItem', 'dynamodb:Query'],
        Effect: 'Allow',
        Resource: `arn:aws:dynamodb:${REGION}:${ACCOUNT}:table/${METRICS_TABLE_NAME}`,
      },
      {
        Action: ['dynamodb:GetItem', 'dynamodb:Query'],
        Effect: 'Allow',
        Resource: `arn:aws:dynamodb:${REGION}:${ACCOUNT}:table/${LOCATION_TABLE_NAME}`,
      },
      {
        Action: 'iot:GetThingShadow',
        Effect: 'Allow',
        Resource: [
          `${thing}/*/gps`,
          `${thing}/*/helios`,
          `${thing}/*/net`,
          `${thing}/*/ptz`,
          `${thing}/*/stream`,
          `${thing}/*/synology`,
        ],
      },
      {
        Action: ['iot:StartCommandExecution', 'iot:GetCommandExecution'],
        Effect: 'Allow',
        Resource: [
          `${command}/helios-net-wifi-set-v1`,
          `${command}/helios-net-wifi-remove-v1`,
          `${command}/helios-net-cellular-set-v1`,
          `${command}/helios-net-cellular-remove-v1`,
          `${command}/helios-net-shaping-set-v1`,
          `${command}/helios-stream-start-v1`,
          `${command}/helios-stream-stop-v1`,
          `${command}/helios-stream-update-v1`,
          `${command}/helios-stream-status-v1`,
          `${command}/helios-power-reboot-v1`,
          `${command}/helios-power-poweroff-v1`,
          `${command}/helios-ptz-camera-set-v1`,
          `${command}/helios-ptz-camera-remove-v1`,
          `${command}/helios-ptz-preset-recall-v1`,
          `${command}/helios-ptz-preset-save-v1`,
          `${command}/helios-ptz-home-v1`,
          `${thing}/*`,
        ],
      },
    ]);
  });

  it('runs the presence Lambda from the control API package, with its own 30-day log', () => {
    const template = synthesize();
    template.hasResourceProperties('AWS::Lambda::Function', {
      Runtime: 'java25',
      Architectures: ['arm64'],
      Handler: PRESENCE_HANDLER,
      Timeout: 10,
      Environment: {
        Variables: {DEVICES_TABLE: {Ref: tableKeyedBy(template, 'deviceId')}},
      },
    });
    const logs = template.findResources('AWS::Logs::LogGroup', {
      Properties: {RetentionInDays: 30},
    });
    expect(Object.keys(logs).some(id => id.startsWith('PresenceLogs'))).toBe(
      true,
    );
  });

  it('gives the control Lambda one invoke permission per API, for its /v1/control/ routes only', () => {
    // One a route would outgrow the Lambda's 20 KB resource policy.
    const template = synthesize();
    const control = Object.keys(
      template.findResources('AWS::Lambda::Function', {
        Properties: {Handler: CONTROL_API_HANDLER},
      }),
    );
    expect(control).toHaveLength(1);
    const permissions = Object.values(
      template.findResources('AWS::Lambda::Permission', {
        Properties: {FunctionName: {'Fn::GetAtt': [control[0], 'Arn']}},
      }),
    ).map(resource => resource.Properties);
    expect(permissions).toHaveLength(2);
    const sources = permissions.map(permission => {
      expect(permission.Action).toBe('lambda:InvokeFunction');
      expect(permission.Principal).toBe('apigateway.amazonaws.com');
      return JSON.stringify(permission.SourceArn);
    });
    // The REST API's (stage/method/path) and the token API's.
    const restApi = Object.keys(
      template.findResources('AWS::ApiGateway::RestApi'),
    )[0];
    const tokenApi = Object.keys(
      template.findResources('AWS::ApiGatewayV2::Api'),
    )[0];
    expect(sources.filter(s => s.includes(`"Ref":"${restApi}"`))).toEqual([
      expect.stringContaining('/*/*/v1/control/*'),
    ]);
    expect(sources.filter(s => s.includes(`"Ref":"${tokenApi}"`))).toEqual([
      expect.stringContaining('/*/*/v1/control/*'),
    ]);
  });

  it("sends every client's lifecycle events to the presence Lambda, and only that rule may invoke it", () => {
    const template = synthesize();
    const presence = Object.keys(
      template.findResources('AWS::Lambda::Function', {
        Properties: {Handler: PRESENCE_HANDLER},
      }),
    );
    expect(presence).toHaveLength(1);
    template.resourceCountIs('AWS::IoT::TopicRule', 1);
    template.hasResourceProperties('AWS::IoT::TopicRule', {
      TopicRulePayload: {
        Sql: PRESENCE_RULE_SQL,
        AwsIotSqlVersion: '2016-03-23',
        RuleDisabled: false,
        Actions: [
          {Lambda: {FunctionArn: {'Fn::GetAtt': [presence[0], 'Arn']}}},
        ],
      },
    });
    expect(PRESENCE_RULE_SQL).toContain("'$aws/events/presence/+/+'");
    const rule = Object.keys(template.findResources('AWS::IoT::TopicRule'))[0];
    template.hasResourceProperties('AWS::Lambda::Permission', {
      Action: 'lambda:InvokeFunction',
      FunctionName: {'Fn::GetAtt': [presence[0], 'Arn']},
      Principal: 'iot.amazonaws.com',
      SourceArn: {'Fn::GetAtt': [rule, 'Arn']},
      SourceAccount: ACCOUNT,
    });
  });

  it('lets the presence Lambda find devices by thing name and write only their presence', () => {
    const template = synthesize();
    const devices = tableKeyedBy(template, 'deviceId');
    expect(resolveArns(statementsOf(template, 'Presence'))).toEqual([
      {
        Action: 'dynamodb:Query',
        Effect: 'Allow',
        // resolveArns flattens the index ARN's join into one string.
        Resource: `${JSON.stringify({'Fn::GetAtt': [devices, 'Arn']})}/index/thingName`,
      },
      {
        Action: 'dynamodb:UpdateItem',
        Condition: {
          'ForAllValues:StringEquals': {
            'dynamodb:Attributes': ['deviceId', 'presence'],
          },
          StringEqualsIfExists: {'dynamodb:ReturnValues': 'NONE'},
        },
        Effect: 'Allow',
        Resource: {'Fn::GetAtt': [devices, 'Arn']},
      },
    ]);
  });

  it('defines the Helios commands with one payload template', () => {
    const template = synthesize();
    const commands = Object.values(template.findResources('AWS::IoT::Command'));
    expect(commands.map(c => c['Properties']['CommandId']).sort()).toEqual([
      'helios-net-cellular-remove-v1',
      'helios-net-cellular-set-v1',
      'helios-net-shaping-set-v1',
      'helios-net-wifi-remove-v1',
      'helios-net-wifi-set-v1',
      'helios-power-poweroff-v1',
      'helios-power-reboot-v1',
      'helios-ptz-camera-remove-v1',
      'helios-ptz-camera-set-v1',
      'helios-ptz-home-v1',
      'helios-ptz-preset-recall-v1',
      'helios-ptz-preset-save-v1',
      'helios-stream-start-v1',
      'helios-stream-status-v1',
      'helios-stream-stop-v1',
      'helios-stream-update-v1',
    ]);
    const names: Record<string, [string, string]> = {
      'helios-net-wifi-set-v1': ['net', 'wifi.set'],
      'helios-net-wifi-remove-v1': ['net', 'wifi.remove'],
      'helios-net-cellular-set-v1': ['net', 'cellular.set'],
      'helios-net-cellular-remove-v1': ['net', 'cellular.remove'],
      'helios-net-shaping-set-v1': ['net', 'shaping.set'],
      'helios-stream-start-v1': ['stream', 'start'],
      'helios-stream-stop-v1': ['stream', 'stop'],
      'helios-stream-update-v1': ['stream', 'update'],
      'helios-stream-status-v1': ['stream', 'status'],
      'helios-power-reboot-v1': ['power', 'reboot'],
      'helios-power-poweroff-v1': ['power', 'poweroff'],
      'helios-ptz-camera-set-v1': ['ptz', 'camera.set'],
      'helios-ptz-camera-remove-v1': ['ptz', 'camera.remove'],
      'helios-ptz-preset-recall-v1': ['ptz', 'preset.recall'],
      'helios-ptz-preset-save-v1': ['ptz', 'preset.save'],
      'helios-ptz-home-v1': ['ptz', 'home'],
    };
    for (const command of commands) {
      const properties = command['Properties'];
      expect(properties['Namespace']).toBe('AWS-IoT');
      expect(properties['Preprocessor']).toEqual({
        AwsJsonSubstitution: {OutputFormat: 'JSON'},
      });
      expect(properties['MandatoryParameters']).toEqual([
        {
          Name: 'args',
          Type: 'STRING',
          Description: "The command's arguments: base64 of their JSON.",
        },
      ]);
      const payload = JSON.parse(properties['PayloadTemplate']);
      const [module, name] = names[properties['CommandId']];
      expect(payload).toEqual({
        module,
        name,
        timeout_s: '${aws:iot:commandexecution::executionTimeoutSec}',
        args: '${aws:iot:commandexecution::parameter:args}',
      });
    }
  });

  it('leaves the device routes open and signs the admin and control routes with IAM', () => {
    const template = synthesize();
    const methods = Object.values(
      template.findResources('AWS::ApiGateway::Method'),
    ).map(method => [
      method['Properties']['HttpMethod'],
      method['Properties']['AuthorizationType'],
    ]);
    expect(methods.sort()).toEqual(
      [
        // Admin (PUT: status, access, pin, challenge-key).
        ['DELETE', 'AWS_IAM'],
        ['GET', 'AWS_IAM'],
        ['PATCH', 'AWS_IAM'],
        ['POST', 'AWS_IAM'],
        ['PUT', 'AWS_IAM'],
        ['PUT', 'AWS_IAM'],
        ['PUT', 'AWS_IAM'],
        ['PUT', 'AWS_IAM'],
        // Device: bootstrap and challenge open, the egress echo signed.
        ['POST', 'NONE'],
        ['POST', 'NONE'],
        ['GET', 'AWS_IAM'],
        // Control: every route in CONTROL_ROUTES (the next test checks
        // their paths).
        ...CONTROL_ROUTES.map(route => [route.method, 'AWS_IAM']),
      ].sort(),
    );
    // Every method proxies to a Lambda except the egress echo, a mock (its
    // own test checks it).
    const integrations = Object.values(
      template.findResources('AWS::ApiGateway::Method'),
    ).map(method => method['Properties']['Integration']['Type']);
    expect(integrations.filter(type => type !== 'AWS_PROXY')).toEqual(['MOCK']);
    const paths = Object.values(
      template.findResources('AWS::ApiGateway::Resource'),
    ).map(resource => resource['Properties']['PathPart']);
    expect(paths.sort()).toEqual(
      [
        'v1',
        'device',
        'bootstrap',
        'challenge',
        'egress',
        'admin',
        'devices',
        '{deviceId}',
        'status',
        'access',
        'pin',
        'challenge-key',
        'control',
        'devices',
        '{deviceId}',
        'name',
        'inputs',
        'profiles',
        'location',
        'locations',
        'uplinks',
        'shaping',
        'reboot',
        'power-off',
        'wifi',
        'networks',
        'cellular',
        'hotspots',
        'streams',
        '{streamId}',
        'start',
        'stop',
        'destination',
        'status',
        'sessions',
        'metrics',
        'cameras',
        '{cameraId}',
        'home',
        'presets',
        '{preset}',
        'recall',
        'save',
      ].sort(),
    );
  });

  it('signs every control route with IAM, the same routes as the token API', () => {
    const template = synthesize();
    const resources = template.findResources('AWS::ApiGateway::Resource');
    // A resource's full path, from its parents' path parts.
    const path = (id: string): string => {
      const resource = resources[id];
      if (resource === undefined) {
        return '';
      }
      const {ParentId, PathPart} = resource['Properties'];
      return `${path(ParentId['Ref'] ?? '')}/${PathPart}`;
    };
    const control = Object.values(
      template.findResources('AWS::ApiGateway::Method'),
    )
      .map(method => method['Properties'])
      .filter(method => method['ResourceId']['Ref'] !== undefined)
      .map(method => ({
        route: `${method['HttpMethod']} ${path(method['ResourceId']['Ref'])}`,
        authorization: method['AuthorizationType'],
      }))
      .filter(({route}) => route.includes(' /v1/control/'));
    expect(control.map(({route}) => route).sort()).toEqual(
      CONTROL_ROUTES.map(route => `${route.method} ${route.path}`).sort(),
    );
    expect(new Set(control.map(({authorization}) => authorization))).toEqual(
      new Set(['AWS_IAM']),
    );
  });

  it('serves the API dual-stack on its execute-api name', () => {
    synthesize().hasResourceProperties('AWS::ApiGateway::RestApi', {
      Name: 'helios-bootstrap',
      EndpointConfiguration: {Types: ['REGIONAL'], IpAddressType: 'dualstack'},
    });
  });

  it("echoes the caller's address from API Gateway itself, signed with IAM", () => {
    const template = synthesize();
    const egress = Object.entries(
      template.findResources('AWS::ApiGateway::Resource'),
    ).find(([, resource]) => resource['Properties']['PathPart'] === 'egress');
    expect(egress).toBeDefined();
    const methods = Object.values(
      template.findResources('AWS::ApiGateway::Method', {
        Properties: {ResourceId: {Ref: egress![0]}},
      }),
    );
    expect(methods).toHaveLength(1);
    const method = methods[0]['Properties'];
    expect(method['HttpMethod']).toBe('GET');
    expect(method['AuthorizationType']).toBe('AWS_IAM');
    expect(method['Integration']['Type']).toBe('MOCK');
    const template200 =
      method['Integration']['IntegrationResponses'][0]['ResponseTemplates'][
        'application/json'
      ];
    expect(template200).toBe(EGRESS_RESPONSE_TEMPLATE);
    // Only API Gateway's own view of the connection, never a header.
    expect(EGRESS_RESPONSE_TEMPLATE).toContain('$context.identity.sourceIp');
    expect(EGRESS_RESPONSE_TEMPLATE).not.toMatch(/\$input|\$method|header/i);
  });

  it('throttles the stage', () => {
    synthesize().hasResourceProperties('AWS::ApiGateway::Stage', {
      StageName: BOOTSTRAP_STAGE,
      MethodSettings: [
        Match.objectLike({
          HttpMethod: '*',
          ResourcePath: '/*',
          ThrottlingRateLimit: THROTTLE_RATE_PER_SECOND,
          ThrottlingBurstLimit: THROTTLE_BURST,
        }),
      ],
    });
  });

  it("doesn't change the account-wide API Gateway settings", () => {
    const template = synthesize();
    template.resourceCountIs('AWS::ApiGateway::Account', 0);
    // Only the four functions' roles.
    template.resourceCountIs('AWS::IAM::Role', 4);
  });
});

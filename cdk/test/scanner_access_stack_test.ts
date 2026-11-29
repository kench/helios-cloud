import {Match, Template} from 'aws-cdk-lib/assertions';

import {DEVICE_POLICY_NAME} from '../lib/device_identity_stack';
import {
  LOOKUP_TABLES,
  SCANNER_POLICY_NAME,
  SCANNER_ROLE_ALIAS_NAME,
  SCANS_TABLE,
} from '../lib/scanner_access_stack';

import {ACCOUNT, REGION, resolveArns, testStack} from './test_stack';

const TABLE = `arn:aws:dynamodb:${REGION}:${ACCOUNT}:table`;

function synthesize(): Template {
  return Template.fromStack(testStack().scannerAccess);
}

/** Returns the statements of the only resource of `type` in the template. */
function statements(
  template: Template,
  type: string,
  documentProperty: string,
): unknown {
  const resources = Object.values(template.findResources(type));
  expect(resources).toHaveLength(1);
  const document = resources[0]['Properties'][documentProperty];
  return resolveArns(document['Statement']);
}

describe('ScannerAccessStack', () => {
  it('lets the credentials provider assume the scanner role', () => {
    synthesize().hasResourceProperties('AWS::IAM::Role', {
      AssumeRolePolicyDocument: {
        Statement: [
          {
            Action: 'sts:AssumeRole',
            Effect: 'Allow',
            Principal: {Service: 'credentials.iot.amazonaws.com'},
          },
        ],
      },
      ManagedPolicyArns: Match.absent(),
      Policies: Match.absent(),
    });
  });

  it("allows only the check-in's single-item calls on SOBA's tables", () => {
    const template = synthesize();
    template.resourceCountIs('AWS::IAM::Policy', 1);
    expect(statements(template, 'AWS::IAM::Policy', 'PolicyDocument')).toEqual([
      {
        Action: ['dynamodb:PutItem', 'dynamodb:GetItem'],
        Effect: 'Allow',
        Resource: `${TABLE}/BarcodeScans`,
      },
      {
        Action: 'dynamodb:GetItem',
        Effect: 'Allow',
        Resource: [
          `${TABLE}/BevyTickets`,
          `${TABLE}/TwitchAccountsBevyTickets`,
          `${TABLE}/TwitchAccounts`,
        ],
      },
    ]);
    // No write to the ticket tables (Bevy's check_in_date stays unset).
    expect(LOOKUP_TABLES).not.toContain(SCANS_TABLE);
  });

  it('creates the role alias for the scanner role', () => {
    const template = synthesize();
    const roles = Object.keys(template.findResources('AWS::IAM::Role'));
    expect(roles).toHaveLength(1);
    template.hasResourceProperties('AWS::IoT::RoleAlias', {
      RoleAlias: SCANNER_ROLE_ALIAS_NAME,
      RoleArn: {'Fn::GetAtt': [roles[0], 'Arn']},
      CredentialDurationSeconds: Match.absent(),
    });
  });

  it('lets a certificate with the scanner policy assume only that alias', () => {
    const template = synthesize();
    const alias = Object.keys(template.findResources('AWS::IoT::RoleAlias'));
    expect(alias).toHaveLength(1);
    template.hasResourceProperties('AWS::IoT::Policy', {
      PolicyName: SCANNER_POLICY_NAME,
    });
    expect(SCANNER_POLICY_NAME).not.toBe(DEVICE_POLICY_NAME);
    expect(statements(template, 'AWS::IoT::Policy', 'PolicyDocument')).toEqual([
      {
        Action: 'iot:AssumeRoleWithCertificate',
        Effect: 'Allow',
        Resource: {'Fn::GetAtt': [alias[0], 'RoleAliasArn']},
      },
    ]);
  });

  it("leaves the device role and policy without SOBA's tables", () => {
    const device = JSON.stringify(
      Template.fromStack(testStack().deviceIdentity).toJSON(),
    );
    expect(device).not.toContain('dynamodb');
    expect(device).not.toContain(SCANNER_ROLE_ALIAS_NAME);
  });
});

/**
 * @fileoverview The scanner's own AWS access for the SOBA ticket check-in
 * (Helios LLD 14, section 6): an IAM role with only the DynamoDB calls the
 * check-in makes, a role alias for it, and an AWS IoT policy that lets a
 * certificate get that role's credentials. The policy is attached only to
 * scanner certificates, next to helios-device-policy, so other Helios devices
 * can't read SOBA's tables.
 *
 * The tables belong to SOBA's own stack (kench/soba-cdk, lib/dynamodb.ts) in
 * the same account and region, so they're named by ARN rather than imported.
 */

import {NestedStack} from 'aws-cdk-lib';
import type {NestedStackProps} from 'aws-cdk-lib';
import {
  Effect,
  PolicyDocument,
  PolicyStatement,
  Role,
  ServicePrincipal,
} from 'aws-cdk-lib/aws-iam';
import {CfnPolicy, CfnRoleAlias} from 'aws-cdk-lib/aws-iot';
import type {Construct} from 'constructs';

/**
 * The AWS IoT policy attached to scanner certificates, besides
 * helios-device-policy. helios-provisioning attaches it for
 * `provision-device.sh --target scanner`.
 */
export const SCANNER_POLICY_NAME = 'helios-scanner-policy';

/** The role alias a scanner's helios.toml names as `[aws] role_alias`. */
export const SCANNER_ROLE_ALIAS_NAME = 'helios-scanner-role-alias';

/** SOBA's table of check-in scans, the only one the scanner writes. */
export const SCANS_TABLE = 'BarcodeScans';

/**
 * SOBA's tables the scanner reads, one item at a time, to show a ticket's
 * holder: the ticket, its Twitch account link, and the account.
 */
export const LOOKUP_TABLES = [
  'BevyTickets',
  'TwitchAccountsBevyTickets',
  'TwitchAccounts',
] as const;

/** The service principal of the AWS IoT credentials provider. */
const CREDENTIALS_PROVIDER = 'credentials.iot.amazonaws.com';

/** The nested stack for the scanner's access to SOBA's tables. */
export class ScannerAccessStack extends NestedStack {
  /** The IAM role that scanners' temporary credentials are for. */
  readonly scannerRole: Role;

  /** The role alias that points to {@link scannerRole}. */
  readonly roleAlias: CfnRoleAlias;

  /** The AWS IoT policy that lets a certificate use {@link roleAlias}. */
  readonly scannerPolicy: CfnPolicy;

  constructor(scope: Construct, id: string, props?: NestedStackProps) {
    super(scope, id, {
      description:
        'Helios scanner: SOBA ticket check-in access (role, role alias, IoT policy)',
      ...props,
    });

    const table = (name: string) =>
      this.formatArn({
        service: 'dynamodb',
        resource: 'table',
        resourceName: name,
      });

    this.scannerRole = new Role(this, 'ScannerRole', {
      assumedBy: new ServicePrincipal(CREDENTIALS_PROVIDER),
      description:
        'Temporary AWS credentials for Helios scanners: SOBA ticket check-in',
    });
    // A scan is written with a conditional put that keeps the first one, and
    // read back for the time of the first scan on a rescan.
    this.scannerRole.addToPolicy(
      new PolicyStatement({
        actions: ['dynamodb:PutItem', 'dynamodb:GetItem'],
        resources: [table(SCANS_TABLE)],
      }),
    );
    // Single-item reads by key only: no queries, scans or index reads, and no
    // writes (Bevy's check_in_date is never set, owner 2026-11-29).
    this.scannerRole.addToPolicy(
      new PolicyStatement({
        actions: ['dynamodb:GetItem'],
        resources: LOOKUP_TABLES.map(table),
      }),
    );

    // The credential lifetime stays at the default of 1 hour, as for devices.
    this.roleAlias = new CfnRoleAlias(this, 'ScannerRoleAlias', {
      roleAlias: SCANNER_ROLE_ALIAS_NAME,
      roleArn: this.scannerRole.roleArn,
    });

    this.scannerPolicy = new CfnPolicy(this, 'ScannerPolicy', {
      policyName: SCANNER_POLICY_NAME,
      policyDocument: new PolicyDocument({
        statements: [
          new PolicyStatement({
            effect: Effect.ALLOW,
            actions: ['iot:AssumeRoleWithCertificate'],
            resources: [this.roleAlias.attrRoleAliasArn],
          }),
        ],
      }),
    });
  }
}

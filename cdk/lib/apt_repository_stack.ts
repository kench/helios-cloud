/**
 * @fileoverview The Helios APT repository: where the Debian devices (the relay
 * and transcoder boards) get Helios releases, and where the helios repo's
 * release workflow publishes them.
 *
 * The repository is a private S3 bucket behind a CloudFront distribution,
 * public over HTTPS at the distribution's default domain. Packages are signed
 * by the release workflow (APT checks the signed `InRelease` file), so the
 * transport doesn't need to be trusted. Only the helios repo's workflow, run
 * for a `v*` tag, can publish: it assumes the publisher role through GitHub's
 * OIDC provider, writes its own pool, suite and key (below), and invalidates
 * the changed indices.
 *
 * A second publisher, helios-packages (board-specific packages such as FFmpeg
 * builds and srtla), has its own role, key and suite, and may only write its
 * own paths. A third, helios-console (the web console as a Debian package,
 * for the boards' on-device console), works the same way with suite `console`.
 *
 * Layout:
 *
 *  - `pool/main/h/helios/*.deb`: Helios packages, never changed once uploaded.
 *  - `dists/stable/...`: Helios's indices and `InRelease`, replaced at each
 *    release.
 *  - `keys/helios-archive-keyring.asc`: Helios's public signing key.
 *  - `synology/`: Helios's Synology package source for DSM's Package Center:
 *    `packages.json` (the catalog, replaced at each release), the `.spk`
 *    files (never changed once uploaded) and the icon. DSM asks for the
 *    catalog with a GET (its details in the query string, which the cache
 *    ignores) and checks the `.spk` against the catalog's `md5`. The `.spk`
 *    isn't signed (DSM 7 dropped package signing), so this path relies on
 *    HTTPS and on only the release workflow being able to write it.
 *  - `pool/trixie/...`, `dists/trixie/...`: helios-packages' suite.
 *  - `keys/helios-packages-archive-keyring.asc`: its public signing key.
 *  - `pool/console/...`, `dists/console/...`: helios-console's suite.
 *  - `keys/helios-console-archive-keyring.asc`: its public signing key.
 */

import {Duration, NestedStack, RemovalPolicy} from 'aws-cdk-lib';
import type {NestedStackProps} from 'aws-cdk-lib';
import {
  CachePolicy,
  Distribution,
  PriceClass,
  ViewerProtocolPolicy,
} from 'aws-cdk-lib/aws-cloudfront';
import {S3BucketOrigin} from 'aws-cdk-lib/aws-cloudfront-origins';
import {
  OpenIdConnectPrincipal,
  OpenIdConnectProvider,
  PolicyStatement,
  Role,
} from 'aws-cdk-lib/aws-iam';
import type {IOpenIdConnectProvider} from 'aws-cdk-lib/aws-iam';
import {
  BlockPublicAccess,
  Bucket,
  BucketEncryption,
  BucketNamespace,
  ObjectOwnership,
} from 'aws-cdk-lib/aws-s3';
import type {Construct} from 'constructs';

/** The bucket name's prefix; S3 adds `-<account>-<region>-an`. */
export const APT_BUCKET_PREFIX = 'helios-apt';

/** The publisher role's name, for the helios repo's release workflow. */
export const APT_PUBLISHER_ROLE_NAME = 'helios-apt-publisher';

/**
 * The key prefixes the publisher may write: Helios's own pool and suite, and
 * its Synology package source, not the other publishers' (`trixie`,
 * `console`).
 */
export const APT_PUBLISHED_PREFIXES = [
  'pool/main/h/helios/',
  'dists/stable/',
  'synology/',
];

/** Helios's public key, the one other object the publisher may write. */
export const APT_KEY_OBJECT = 'keys/helios-archive-keyring.asc';

/** The GitHub repository that publishes, with GitHub's immutable IDs. */
export const RELEASE_REPOSITORY = {
  /** `kench`, user ID 34564. */
  owner: 'kench@34564',
  /** `helios`, repository ID 1464316682. */
  name: 'helios@1464316682',
};

/** The OIDC subject of the helios repo's workflow runs for `v*` tags. */
export const RELEASE_SUBJECT =
  `repo:${RELEASE_REPOSITORY.owner}/${RELEASE_REPOSITORY.name}` +
  ':ref:refs/tags/v*';

/** The helios-packages publisher role's name, for its release workflow. */
export const PACKAGES_PUBLISHER_ROLE_NAME = 'helios-packages-publisher';

/** The key prefixes the helios-packages publisher may write. */
export const PACKAGES_PUBLISHED_PREFIXES = ['pool/trixie/', 'dists/trixie/'];

/** The helios-packages public key, the one other object it may write. */
export const PACKAGES_KEY_OBJECT = 'keys/helios-packages-archive-keyring.asc';

/** The helios-packages repository, with GitHub's immutable IDs. */
export const PACKAGES_REPOSITORY = {
  /** `kench`, user ID 34564. */
  owner: 'kench@34564',
  /** `helios-packages`, repository ID 1466772735. */
  name: 'helios-packages@1466772735',
};

/**
 * The OIDC subject of helios-packages' workflow runs for its release tags,
 * `<package>/<version>` (for example `helios-srtla-send/4.1.0-1`).
 */
export const PACKAGES_RELEASE_SUBJECT =
  `repo:${PACKAGES_REPOSITORY.owner}/${PACKAGES_REPOSITORY.name}` +
  ':ref:refs/tags/*/*';

/** The helios-console publisher role's name, for its release workflow. */
export const CONSOLE_PUBLISHER_ROLE_NAME = 'helios-console-publisher';

/** The key prefixes the helios-console publisher may write. */
export const CONSOLE_PUBLISHED_PREFIXES = ['pool/console/', 'dists/console/'];

/** The helios-console public key, the one other object it may write. */
export const CONSOLE_KEY_OBJECT = 'keys/helios-console-archive-keyring.asc';

/** The helios-console repository, with GitHub's immutable IDs. */
export const CONSOLE_REPOSITORY = {
  /** `kench`, user ID 34564. */
  owner: 'kench@34564',
  /** `helios-console`, repository ID 1475083171. */
  name: 'helios-console@1475083171',
};

/** The OIDC subject of helios-console's workflow runs for `v*` tags. */
export const CONSOLE_RELEASE_SUBJECT =
  `repo:${CONSOLE_REPOSITORY.owner}/${CONSOLE_REPOSITORY.name}` +
  ':ref:refs/tags/v*';

/** What a publisher role may do. */
interface PublisherSettings {
  /** The role's name. */
  readonly roleName: string;
  /** The OIDC subject (StringLike) of the workflow runs that may assume it. */
  readonly subject: string;
  /** The role's description. */
  readonly description: string;
  /** Key prefixes it may list, read and write. */
  readonly prefixes: string[];
  /** Single objects it may also read and write. */
  readonly objects?: string[];
}

/** How long replaced or deleted object versions are kept, to undo a bad publish. */
const NONCURRENT_VERSION_DAYS = 30;

/** The nested stack for the APT repository. */
export class AptRepositoryStack extends NestedStack {
  /** The bucket that holds the repository. */
  readonly bucket: Bucket;

  /** The public HTTPS front of the repository. */
  readonly distribution: Distribution;

  /** The role helios's release workflow assumes to publish. */
  readonly publisherRole: Role;

  /** The role helios-packages' release workflow assumes to publish. */
  readonly packagesPublisherRole: Role;

  /** The role helios-console's release workflow assumes to publish. */
  readonly consolePublisherRole: Role;

  constructor(scope: Construct, id: string, props?: NestedStackProps) {
    super(scope, id, {
      description: 'Helios APT repository: S3, CloudFront and the publishers',
      ...props,
    });

    this.bucket = new Bucket(this, 'Bucket', {
      bucketNamePrefix: APT_BUCKET_PREFIX,
      bucketNamespace: BucketNamespace.ACCOUNT_REGIONAL,
      blockPublicAccess: BlockPublicAccess.BLOCK_ALL,
      objectOwnership: ObjectOwnership.BUCKET_OWNER_ENFORCED,
      encryption: BucketEncryption.S3_MANAGED,
      enforceSSL: true,
      minimumTLSVersion: 1.2,
      // Releases overwrite the indices; earlier versions are kept for a while
      // so a bad publish can be rolled back.
      versioned: true,
      lifecycleRules: [
        {
          noncurrentVersionExpiration: Duration.days(NONCURRENT_VERSION_DAYS),
        },
      ],
      removalPolicy: RemovalPolicy.RETAIN,
    });

    this.distribution = new Distribution(this, 'Distribution', {
      comment: 'Helios APT repository',
      defaultBehavior: {
        origin: S3BucketOrigin.withOriginAccessControl(this.bucket),
        viewerProtocolPolicy: ViewerProtocolPolicy.REDIRECT_TO_HTTPS,
        // Packages never change, and each release invalidates `dists/*`.
        cachePolicy: CachePolicy.CACHING_OPTIMIZED,
      },
      // North America and Europe: where the devices are.
      priceClass: PriceClass.PRICE_CLASS_100,
    });

    const github = OpenIdConnectProvider.fromOpenIdConnectProviderArn(
      this,
      'GitHub',
      this.formatArn({
        service: 'iam',
        region: '',
        resource: 'oidc-provider',
        resourceName: 'token.actions.githubusercontent.com',
      }),
    );
    this.publisherRole = this.createPublisher(github, 'PublisherRole', {
      roleName: APT_PUBLISHER_ROLE_NAME,
      subject: RELEASE_SUBJECT,
      description: 'Publish Helios releases to the APT repository',
      prefixes: APT_PUBLISHED_PREFIXES,
      objects: [APT_KEY_OBJECT],
    });
    this.packagesPublisherRole = this.createPublisher(
      github,
      'PackagesPublisherRole',
      {
        roleName: PACKAGES_PUBLISHER_ROLE_NAME,
        subject: PACKAGES_RELEASE_SUBJECT,
        description: 'Publish helios-packages releases to the trixie suite',
        prefixes: PACKAGES_PUBLISHED_PREFIXES,
        objects: [PACKAGES_KEY_OBJECT],
      },
    );
    this.consolePublisherRole = this.createPublisher(
      github,
      'ConsolePublisherRole',
      {
        roleName: CONSOLE_PUBLISHER_ROLE_NAME,
        subject: CONSOLE_RELEASE_SUBJECT,
        description: 'Publish helios-console releases to the console suite',
        prefixes: CONSOLE_PUBLISHED_PREFIXES,
        objects: [CONSOLE_KEY_OBJECT],
      },
    );
  }

  /**
   * A role that a GitHub workflow assumes through OIDC to publish: it may list,
   * read and write `settings.prefixes` and `settings.objects` (never delete)
   * and invalidate the distribution.
   */
  private createPublisher(
    github: IOpenIdConnectProvider,
    id: string,
    settings: PublisherSettings,
  ): Role {
    const role = new Role(this, id, {
      roleName: settings.roleName,
      assumedBy: new OpenIdConnectPrincipal(github, {
        StringEquals: {
          'token.actions.githubusercontent.com:aud': 'sts.amazonaws.com',
        },
        StringLike: {
          'token.actions.githubusercontent.com:sub': settings.subject,
        },
      }),
      description: settings.description,
      maxSessionDuration: Duration.hours(1),
    });
    const objects = settings.objects ?? [];
    role.addToPolicy(
      new PolicyStatement({
        actions: ['s3:ListBucket'],
        resources: [this.bucket.bucketArn],
        conditions: {
          StringLike: {
            's3:prefix': [
              ...settings.prefixes.map(prefix => `${prefix}*`),
              ...objects,
            ],
          },
        },
      }),
    );
    role.addToPolicy(
      new PolicyStatement({
        actions: ['s3:GetObject', 's3:PutObject'],
        resources: [
          ...settings.prefixes.map(prefix =>
            this.bucket.arnForObjects(`${prefix}*`),
          ),
          ...objects.map(object => this.bucket.arnForObjects(object)),
        ],
      }),
    );
    this.distribution.grantCreateInvalidation(role);
    return role;
  }

  /** The repository's base URL, for APT sources. */
  get repositoryUrl(): string {
    return `https://${this.distribution.distributionDomainName}`;
  }
}

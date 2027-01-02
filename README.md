# BusyStack WebDAV Server

Development branch for a standalone service. Official publication requires
owner approval.

Authenticated personal and mounted file trees support WebDAV classes 1,
2 and 3. OPTIONS describes the methods supported for each resource kind.
Read and write grants still apply. The separate principal directory exposes
only access-control discovery and reports. Send unencoded request bodies.
An unsupported content coding returns 415 with Accept-Encoding identity.

The [conformance matrix](docs/conformance.md) maps behavior to tests and
documents storage recovery boundaries. The qualification record ties
execution results to the exact source and packaged artifacts.

## Build

Use Temurin 25, Docker and the checked-in Maven wrapper. The GitHub workflow
verifies the candidate archive, source and Maven hashes in scripts/stage-common.sh.
For a local prepublication build, extract that verified Maven archive to an
empty directory and export its absolute path as BUSYSTACK_DAV_STAGE. Use
`MAVEN_OPTS="-Dmaven.repo.local=$(mktemp -d)" bash scripts/verify-storage.sh`, then run
`bash scripts/package.sh` in a clean checkout. A release build requires
published common coordinates with the staging variable unset. Configure
Maven server ID `busystack-release` with authenticated read access to
the GitHub Packages registry of busystack/dav-server-common. Keep Maven
credentials in private settings outside the checkout.

## Candidate verification and updates

The source version is the direct Maven project version. Packaging requires
Python 3.11+, a clean checkout and an empty target/candidate directory.
The packager refuses to overwrite an existing archive. It checks the common
library SHA-256, executable coordinates, SBOM, image ID, non-root user,
source revision and distribution inventory. It writes one Linux AMD64
archive, a machine-readable receipt and checksums to target/candidate.
The packaged restart, restore and browser gates consume that archive.
Only a successful job uploads a candidate.

Verify the Actions ZIP digest from the run, then inspect the receipt and
SOURCE. To repeat acceptance, check out that exact commit, place the ZIP
contents in target/candidate, verify the inventory there, set unique numeric
GITHUB_RUN_ID and GITHUB_RUN_ATTEMPT values, and run
the following commands from that checkout.

```bash
bash scripts/verify-package.sh
bash scripts/verify-storage.sh --verify-package
bash scripts/verify-browser.sh direct
bash scripts/verify-browser.sh root
bash scripts/verify-browser.sh proxy
```

Each browser run uses a fresh deployment. The proxy mode starts a pinned
nginx container with a trusted TLS upstream and the original request URI.
The other two modes exercise the packaged TLS connector directly.
Use disposable isolated volumes. The scripts remove their own fixtures.

Before an update, stop all writers, back up the private deployment and
rehearse a restore. Keep the old bundle and configuration. Load and verify
the new bundle into a separate directory. Preserve the Compose project
name, database, volumes, service URL and secret paths. Start with
`docker compose up -d --wait` and verify a known resource. A failed
migration requires investigation. Recover from the backup into an
isolated project if rollback requires the old schema.

A staged receipt is for development. For production, first obtain owner
approval for integration and publish the exact common release. Clear the
stage variable, build the integrated source from an empty authenticated
cache and compare the embedded common checksum to the published JAR.
Repeat all acceptance and retain the source ID, workflow run, ZIP digest,
image ID, executable, SBOM and archive hashes. An unstaged receipt alone
cannot prove registry origin. Requalify any changed source or artifact.
Promote the verified archive intact only after release approval. Publish
the version tag at the tested commit and the exact included image. Stop
on an existing conflicting tag or asset. Record the registry manifest
digest separately from the local image ID. Never retag latest or move a
published version.

## Candidate installation

On Linux AMD64 with Docker and Compose v2.24.4 or newer, extract the verified
Actions ZIP and verify the outer SHA-256 using the independent CI record.
Run `sha256sum -c SHA256SUMS`, then extract the single Linux tarball into
an empty directory. In that directory repeat `sha256sum -c SHA256SUMS` and
then verify the loaded image with Python 3.9 or newer.

```bash
docker load -i image.tar.gz
. ./image.env
python3 scripts/image-config.py --verify "$BUSYSTACK_APPLICATION_IMAGE"
```

`image.id` contains the SHA-256 of the image configuration, including layer
digests. Docker may display an index or manifest digest as the local image
ID. The verifier reads the saved configuration in that case. Stop on any
verification failure. Keep the outer candidate.json receipt for update and audit.
Copy image.env to .env. Configure BUSYSTACK_PUBLIC_BASE_URL and BUSYSTACK_ISSUER
with the same HTTPS URL without a trailing slash. Keep any URL prefix intact
at your TLS reverse proxy. Set BUSYSTACK_DATABASE_PASSWORD_FILE and
BUSYSTACK_POSTGRES_ADMIN_PASSWORD_FILE to absolute paths outside this directory
with separate, randomly generated passwords. Use a private directory and allow
the container users to read their mounted secrets. Keep the Compose project
and volumes separate from any other service. The database has no published port.

Run `docker compose up -d --wait`. The HTTP port binds to loopback on
8082. Readiness checks the application and database.
OIDC is disabled by default. Treat database and secret backups as sensitive.
Do not use this development candidate for production data.

To initialize an empty installation run the following offline command from the bundle directory.

`bash scripts/initialize.sh`

Use the single-use code at /setup within 15 minutes. Register a passkey, complete verification, and issue a named application password from the account page. Use the displayed username and application password over HTTPS.

To decommission, stop all writers and take a verified offline backup including
retained content, configuration and secrets. With the original Compose files
and project name, run `docker compose down` without the volume removal flag.
This retains the named volumes. Retain the private bucket separately. Revoke
service access and retire the volumes, bucket and private credentials only
under the operator's approved retention and recovery procedures.

## Storage and file access

The service root is `/dav/` below the configured HTTPS base. Each account
has a separate file tree. Names are case sensitive and use exact Unicode
sequences. The filesystem uses UUIDs in a private writable directory set by
BUSYSTACK_FILES (default /var/lib/busystack). Use a filesystem supporting
hard links, directory fsync and atomic link creation. Every application
instance must mount the same durable directory. Keep the volume private.

The optional S3 implementation selects BUSYSTACK_STORAGE=s3 with
BUSYSTACK_S3_ENDPOINT, BUSYSTACK_S3_REGION and BUSYSTACK_S3_BUCKET.
Use an isolated private bucket with the AWS SDK default credential provider.
The implementation requires multipart upload, range reads, object deletion
and immediate read-after-write consistency. It re-reads each object to
verify SHA-256 before committing publication. Configure incomplete multipart
expiration at the provider. The pinned Garage fixture exercises these operations.

For Compose, configure the application service explicitly. Exporting storage
settings only in the operator shell leaves the base service on its filesystem
default. Save the following override as `s3.yaml` beside the verified bundle.

```yaml
services:
  application:
    environment:
      BUSYSTACK_STORAGE: s3
      BUSYSTACK_S3_ENDPOINT: ${BUSYSTACK_S3_SERVICE_ENDPOINT:?Private HTTPS endpoint}
      BUSYSTACK_S3_REGION: ${BUSYSTACK_S3_REGION:?Storage region}
      BUSYSTACK_S3_BUCKET: ${BUSYSTACK_S3_BUCKET:?Dedicated private bucket}
      AWS_SHARED_CREDENTIALS_FILE: /s3/credentials
      AWS_PROFILE: default
      AWS_EC2_METADATA_DISABLED: "true"
    volumes:
      - ${BUSYSTACK_S3_SERVICE_PROFILE:?Absolute service credential file}:/s3/credentials:ro
```

Set BUSYSTACK_S3_SERVICE_PROFILE to a private
[AWS shared credentials file](https://docs.aws.amazon.com/sdkref/latest/guide/file-location.html)
containing only the service's default profile. Grant UID 10001 read access.
Keep it outside the bundle and maintain a separate operator profile for
backup. See the [Java SDK credential chain](https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/credentials-chain.html)
and restrict this service identity to the documented operations on its
dedicated bucket. Configure BUSYSTACK_S3_SERVICE_ENDPOINT to an HTTPS origin
whose name and certificate the application verifies. That origin must be
reachable on the private network. For hardened deployments, use a storage
endpoint on the internal network or an explicitly restricted private route.
Keep the database private.

Append `:s3.yaml` to COMPOSE_FILE after the selected deployment files. For
example, use `export COMPOSE_FILE=compose.yaml:hardened.yaml:s3.yaml` with
the hardened settings. Inspect `docker compose config` privately before
startup. Use those same files for subsequent operations and set the host
endpoint separately as described under offline backup. Select the storage
backend before initial use. Changing the setting does not transfer objects.

BUSYSTACK_QUOTA_BYTES sets the initial per-account quota (64 GiB by default).
Used bytes include retained versions and trash. Pending writes reserve space.
Explicit trash purge releases retained versions. Interrupted
staging expires after one day. A filesystem backup requires stopping every
writer and cleanup worker, then copying all objects together with the
corresponding PostgreSQL backup and configuration before restarting.

### Upload profiles

The standard service uses the `opaque` profile. It accepts arbitrary byte
streams under valid DAV member names up to the owner's remaining quota,
including retained data and outstanding reservations. It never unpacks
archives, transforms files or executes their contents. The client-supplied
media type describes a representation. This service makes no claim of
file-type verification for unrestricted storage. Use it with trusted writers
and treat all downloaded content as untrusted data.

For a deployment requiring extension and content verification on **every**
file, use the `utf8-text` profile together with the scanning settings below.
Set the same environment on every writer and serving process. This example
combines both requirements in a local Compose override. Mount the socket
directory so clamd can replace its socket on restart. UID 10001 must be
able to connect.

```yaml
services:
  application:
    environment:
      BUSYSTACK_UPLOAD_PROFILE: utf8-text
      BUSYSTACK_CLAMD_REQUIRED: "true"
      BUSYSTACK_CLAMD_SOCKET: /run/clamav/clamd.sock
      BUSYSTACK_CLAMD_MAXIMUM: "26214400"
      BUSYSTACK_CLAMD_SECONDS: "120"
    volumes:
      - /run/clamav:/run/clamav:ro
```

Use a dedicated text repository. Only a nonempty name followed by `.txt`
in any letter case can identify a file. Collection names are unaffected.
The maximum file length is 26,214,400 bytes, subject to the smaller available
quota. Empty text is valid. Direct PUT accepts a missing Content-Type or
text/plain with an optional UTF-8 charset. The complete object must decode
as strict UTF-8. Tab, carriage return and line feed are the only permitted
ISO control characters. The server reads back the stored bytes and verifies
their SHA-256 before publication. A mismatched extension returns 403,
excess size 413 and incompatible media or malformed content 415.

Tus PATCH segments remain private. A code point may span multiple segments.
The completed object undergoes the same validation at publish time. Invalid
data leaves the old resource intact. Terminate the rejected upload to release
its reservation or let it expire. COPY, MOVE, trash recovery and version
restoration check the new name and the validation record for each referenced
immutable object. The same rule applies to creating a locked empty file.

Migration V11 adds this record with a false default. Files from the opaque
profile and pre-existing revisions remain unverified. The text profile
refuses to download, copy, move or restore those objects. The upgrade never
deletes or modifies their bytes. Retain an isolated original backup and
import eligible files by ordinary validated PUT to a separate text service.
Do not mark an old object valid by editing the database. All profiles use a
generated download filename, `download.txt` for verified text and
`download.bin` for opaque files. Neither the path nor the request media type
controls the generated extension.

### Download scanning

For untrusted content, including shares writable by untrusted parties,
enable ClamAV on **every** serving replica before accepting that content.
Use a maintained, signature-updated local clamd on a restricted Unix socket.
The default deployment has no antivirus daemon. To preserve unrestricted
storage with scanning, omit only BUSYSTACK_UPLOAD_PROFILE in the example.
This permits arbitrary file types, so the all-file type policy no longer
applies.

Configure the [clamd INSTREAM service](https://docs.clamav.net/manual/Usage/ClamdProtocol.html)
to accept the selected maximum. Set StreamMaxLength, MaxFileSize and MaxScanSize
appropriately and enable AlertExceedsMax to reject incomplete scans.
Keep this maximum within the engine's supported size. Larger objects can
be stored but return 403 on GET with scanning enabled. Verify the effective
service environment and the socket access after deployment.

A configured socket always enables scanning. Requiring scanning without a
socket prevents startup. The service submits the entire immutable object,
even on range requests. Only an explicit clean result permits streaming.
A detected object returns 403. Timeout, invalid responses, missing sockets
and exhausted concurrency return 503. Each process admits four simultaneous
scan exchanges. HEAD, conditional 304 responses and invalid ranges transfer
no file bytes. Scanning runs on downloads, including previously stored content.
It does not quarantine objects, delete stored data or certify arbitrary files
as safe to execute.

### Lock lifetime

LOCK grants one through 600 seconds. The server uses the first acceptable
finite alternative from the Timeout request header and otherwise grants
600 seconds. Read the Timeout response header and DAV:timeout in the lock
discovery response. Refresh before expiry with an empty LOCK and the
existing token in the If header. A refresh preserves the original depth
and lock root. A failed recursive lock does not lock a subset of the tree.

## Offline backup and isolated restoration

Both storage modes require Bash, Python 3.11 or newer, Docker Compose and
GNU coreutils. The scripts verify a UUID, length and SHA-256 inventory
before publishing either archive. Restoration checks the digest files
against their exact archive names. Keep the original names during transport.

PostgreSQL restoration, credential retirement and inventory verification
share a transaction. It checks the current version of every file, all
retained and deleted versions, every published object and the logical
quota totals. Only successful read-back of physical content permits COMMIT.
A stop before COMMIT rolls back the database but may leave private objects
in the isolated target. A lost COMMIT response has an uncertain outcome.
Keep the target offline in both cases and retry on a fresh isolated target.
Do not attach an old database to newly restored objects.

Keep this bundle with its checksums. The tarball preserves script permissions. Stop every application process and job,
including other hosts. Leave the private database running. In the deployment
directory run `bash scripts/backup.sh /private/backup` with a new path.
Protect the archive, the matching .blobs archive, checksums, configuration and original secrets
together. Resume the source with `docker compose up -d --wait`.
The default procedure requires the Compose filesystem volume. For a private
S3 bucket export BUSYSTACK_STORAGE=s3, BUSYSTACK_S3_ENDPOINT,
BUSYSTACK_S3_REGION and BUSYSTACK_S3_BUCKET in the operator shell. The host
endpoint must address the same storage as the service. Use Python 3.11 or
newer and AWS CLI v2 with a private credential profile. Export needs GetObject
on the retained object keys. Restore requires ListBucket, ListBucketMultipartUploads,
PutObject and GetObject, including permission to complete multipart transfers.
Use a fresh database and an isolated empty bucket with no other writers.
Outstanding multipart uploads block restore even on a bucket without keys. Use the
same storage mode for backup and restore. The exported .blobs file contains
published objects in database UUID order. Keep temporary disk space for one
full object in addition to both archives. The scripts fail on missing or
mismatched bytes. On failure leave the service stopped and retry with a new
isolated target. The scripts remove unfinished uploads, tokens and locks
during restoration. Retained versions and trash survive.

Restore trusted backups only. Create an isolated project with fresh volumes,
the same image and configuration, and a separate loopback port. Keep the
application stopped. Run `docker compose up -d --wait database`, then
`bash scripts/restore.sh /private/backup`. Any error requires investigation
before startup. Never retry on a partially populated target. Restore rotates
epochs, disables accounts and removes previous browser sessions, passkeys,
DAV credentials and authorizations. Normal restart retains them. Verify the
identity of each operator before running offline recovery. For a local user
provide a private replacement password file to the local recovery command.
It refuses an active Compose application and uses a temporary owner-only
file under the container's private /tmp mount. Stop other hosts separately.

```sh
bash scripts/recover-local.sh alice < /private/password
```

Externally managed accounts require independent verification of the exact
issuer and immutable subject against trusted records. Restore that provider
and the original client configuration. Run this command with every server
process still stopped. The command fails on a different binding.

```sh
docker compose run --rm --no-deps -T initialization \
  --spring.main.web-application-type=none --busystack.recover-external-account=true \
  --busystack.recovery-username="$ACCOUNT" --busystack.recovery-issuer="$ISSUER" \
  --busystack.recovery-subject="$SUBJECT"
```

Leave unverified accounts disabled. Start the service, sign in through the
appropriate method, enroll new passkeys and issue new application credentials.
The external recovery operation never sets a password. It requires a fresh
provider login. Check a known resource and its properties with a new device.
Check that the pre-restore device credentials are rejected.

## Object storage qualification

Run scripts/verify-storage.sh with Docker, AWS CLI v2, OpenSSL and the staged
library configured. It creates two private volumes and a loopback-only
dxflrs/garage:v2.6.0@sha256:4b5a318fc9fe2fbec5d3af590eeafe05d83492e6411266fa0b9e215c20264013 container.
The script generates ephemeral credentials, verifies bucket access, runs both
backend fixtures, restarts Garage and checks for retained keys and leaked
multipart uploads. It disposes of the container and volumes on exit.

The S3 client uses path-style requests and SDK credentials. It requires
CreateMultipartUpload, UploadPart, CompleteMultipartUpload, ListMultipartUploads,
AbortMultipartUpload,
PutObject for zero bytes, GetObject with ranges and DeleteObject. Cleanup
enumerates incomplete uploads under the exact staging key, compares keys
before aborting and retries failures from durable PostgreSQL work records.
Keep the bucket private to this service. Configure a provider lifecycle
rule for old multipart remnants where available. Each upload
is read back to check its byte length and SHA-256 digest. The HTTP entity tag
comes from the revision UUID. Run `bash scripts/verify-storage.sh --verify-package` after packaging
to check recovery using two fresh Garage instances with independent data
and metadata volumes. This fixture uses an active and a retained file
version, a group grant and a dead property. It rejects pending multipart
uploads and completed objects in a restore destination. It checks exact
restored values and SHA-256 readback.

On the Ubuntu qualification host, run the following additional check against
the exact final executable JAR. Use JDK 25, Linux strace with child tracing
permitted, Python 3.11 or newer and the Docker and AWS CLI prerequisites above.

```sh
bash scripts/verify-storage.sh --verify-interruptions target/webdav-server-0.1.0.jar
```

The command prints the JAR digest and extracts its original classes and SDK
dependencies into a private temporary directory. It exercises real file and
directory sync, link and unlink operations with abrupt process termination
and I/O errors. A loopback fixture then holds specific requests or replies
to stop each worker immediately before and after a durable Garage operation.
Independent object, multipart and part listings establish which effects took
place. Every case retries cleanup twice and preserves unrelated keys. The
fixture owns its bucket, volume and credentials. Keep it isolated from any
installation. The tests cover process stops and failed system calls. They
do not simulate physical loss of a storage device or loss of a Garage quorum.

## Resumable transfer

Use a named DAV credential or a local dav-scoped access token for
/api/v1/uploads under the public base URL. Use TLS and a non-browser client.
Send Tus-Resumable 1.0.0 on each transfer request. POST to create an upload
with Upload-Length and either a Destination header or a target entry in
Upload-Metadata containing the base64-encoded, percent-escaped DAV URL.
The target must name a file. Creation reserves the entire logical length.

HEAD the returned Location to read the committed offset. PATCH with
application/offset+octet-stream and the current Upload-Offset. Each accepted
request adds one independently checked immutable object. A competing writer
receives 409. A process failure before offset commit leaves the old offset
authoritative. An abandoned writer lease expires in 15 minutes. Resume from
the offset reported by HEAD. Uploads expire 24 hours after creation.
DELETE cancels the reservation and queues cleanup.

Transfer completion leaves the file invisible. POST to the upload URL with
/publish appended to reassemble the bytes and publish. Supply applicable DAV
If tokens and HTTP conditions for the target. A destination change returns
412 and preserves the upload until cancellation or expiration. A successful
publication returns 201 or 204 and consumes the session. A new revision,
history entry, quota update and parent change commit together.

A storage failure before the HTTP response starts returns 503. In particular,
a missing, short, long or damaged resumable segment cannot produce a successful
publication. Query the upload offset and inspect the current resource before
retrying a delayed operation. Terminate and restart an upload if the operator
cannot recover its staged bytes. Reject a download that ends before the
declared Content-Length. Once transmission has started, the server cannot
replace its status code with a failure.

## Retention and quotas

The bundle includes openapi.json for the versioned transfer and retention APIs.
Use GET /api/v1/history with a URL-encoded href, then POST to
/api/v1/history/{version}/restore with that same href. Supply the current
If-Match validator to reject competing edits. Restoring appends a new revision.
GET /api/v1/trash lists deleted entries. POST to /api/v1/trash/{id}/restore
to recover a free original name under a live parent. DELETE /api/v1/trash/{id}
permanently purges its contents and retained revisions.

Each logical revision is charged once including every retained revision in
trash. Copies have independent logical charges even when they refer to the same
immutable object. The quota includes active reservations. Set
BUSYSTACK_QUOTA_BYTES before first access to choose the initial quota per
account (default 64 GiB). Old revisions and trash are retained until explicit
purge. Collections retain change metadata for synchronization. Pagination
cursors last 24 hours. Purge detaches content and asynchronously reclaims blobs
only after all revision references and active download leases have gone.
Each worker renews its own stream leases every five minutes. The staging
transaction also pins a new object before a PUT, an unmapped LOCK, a tus
PATCH or final assembly starts writing it. The pin protects that key
independently of the upload deadline. An expired session cannot publish
the result. A lease from a crashed worker can delay collection for up to
24 hours. Cleanup retries use the PostgreSQL row version to retain any
new cleanup request received during a slow deletion.
Keep additional capacity for staged segments and the assembled object.

### Delayed storage operations

Migration V12 adds `public.file_retired_keys`. The collector removes an
unreferenced object, then atomically replaces the matching cleanup record
with its UUID and a recheck time 48 hours in the future. This holds no
content, account identifier or quota charge. A second worker cannot register
a new upload under that key during the wait. When due, the collector claims
only that retirement record, commits, checks for registrations and segment
references, then removes the exact key and any matching multipart IDs only
if it remains unreferenced. A successful check removes only its own claim
generation. A failed check remains queued with a fifteen-minute retry
deadline set at admission. A collector takes the V12 row lock only while
claiming work. No transaction spans the provider call. Restarting a server
preserves the queue. A database restore into new verified storage clears
the old destination's queue before commit.

Size the queue for two days of retired keys plus any backlog. Check the
oldest overdue entry after an outage. Resolve recurring storage errors if
the age keeps rising. Each collector cycle processes up to 50 initial
removals and 100 due rechecks. Use synchronized clocks and configure client,
proxy and provider operation lifetimes so that a disconnected writer's
pending operation settles within 24 hours. The additional day accommodates
retries and clock differences. This bound concerns a pending storage
operation after disconnection. An active upload has its own renewable lease.

If a provider may exceed that window, a suspended writer may have resumed
after its lease or an older installation may have left untracked keys,
perform this inventory before returning the installation to service.

1. Stop every application and cleanup worker, fence suspended hosts and
   confirm with the storage operator that pending requests have drained.
   Keep a recoverable database and content snapshot.
2. Export IDs and states from `public.file_objects`, every non-null
   `public.file_versions.object_id` including retained and trashed versions,
   `public.file_segments.object_id`, `public.file_downloads.object_id` and
   `public.file_retired_keys.id`. Preserve any matching storage entry.
3. Compare a complete paginated provider inventory of object keys and
   multipart uploads under `objects/` or the private filesystem's UUID
   files and partial files. Verify that published content matches its
   database length and SHA-256 before serving. Recover missing or changed
   content from a known good snapshot.
4. Investigate every unmatched entry against writer and provider records.
   Repeat the inventory after the maximum possible delivery delay. Reclaim
   only independently confirmed abandoned UUIDs and exact multipart IDs
   through the operator's storage procedures. Preserve unknown entries
   until ownership and recovery needs are established.

## Search and synchronization

Use SEARCH on the service root or another readable resource. OPTIONS returns
Allow and DASL. Explicitly request DAV:supported-method-set for the methods
on that resource. DAV:supported-query-grammar-set and query-schema-discovery
describe basicsearch. Each request selects a single scope at depth 0, 1 or
infinity. Search and order by displayname, getcontentlength, getcontenttype,
creationdate, getlastmodified or getetag. Supply an ISO 8601 time with a UTC
offset when comparing either date. String comparison is case sensitive. The optional
like operator supports percent and underscore with backslash escaping. The
is-defined operator also checks namespace-qualified dead properties and
live property availability using the same inventory as PROPFIND. The
server rejects unsupported operators, typed literals and caseless requests
with 422. It does not inspect file contents. A 207 with 507 on the arbiter
indicates partial results. At most 500 matching entries are returned.

WebDAV migration V8 records DAV:creationdate for both files and folders.
A rename, overwrite by PUT or restoration of the same resource retains
the timestamp. COPY creates a different resource and a new timestamp.
An older resource has no reliable creation time. For those resources an
explicit request returns 404 for this property and SEARCH treats it as
undefined. During an upgrade keep a backup with matching database and
object data. An incompatible schema stops startup. Correct the reported
conflict before retrying the same release and keep Flyway history intact.

Use DAV:sync-collection with Depth 0 and sync-level 1 on a folder. Submit an
empty sync-token for the initial listing. On 507 within 207, repeat with the
returned token until the page completes. A continuation expires after 24 hours.
Keep separate tokens for each folder. A rejected token requires a fresh sync.
V9 replaces revision-based tokens and expires all earlier cursors. Account
disablement, restore and share revocation invalidate affected cursors.
A mounted continuation whose historical entry left the authorized path
also requires a fresh sync. V10 records the new URL modification time of
moved and recovered descendants without changing immutable revision dates.

## Packaged browser qualification

After packaging and the isolated restore test, run `bash scripts/verify-browser.sh`
on a disposable Linux Docker host with GITHUB_RUN_ID and GITHUB_RUN_ATTEMPT
set to unique numeric identifiers. The test uses its own database, private
test CA, TLS listener under /team and Chromium with a virtual CTAP2 authenticator.
It exercises setup, passkey enrollment and returning sign-in, account creation
and disabling, Basic and Digest credential issuance and independent revocation,
and resource creation, retrieval and deletion. It rejects both a human login
password and a browser session as DAV authentication. The local phase runs with no provider configured.

### Two-process storage qualification

The browser script runs qualification/storage/replicas.py against the same
packaged image in two containers, one PostgreSQL database and one writable
objects volume. It verifies both Docker mount identities. It sends Basic
credentials directly to each process over trusted loopback TLS with a single
public Host. Only the primary offers Digest. It checks concurrent If-Match
and quota races, stops a worker after blob persistence while PostgreSQL
blocks revision or segment insertion, starts a new worker, and checks visible
bytes, lock ownership, cleanup, offsets and resumed publication. It advances
only the disposable staging deadline and lease timestamp to avoid waiting
a day. This topology does not qualify independent host-local disks,
automatic failover or a load-balanced Digest deployment.

## Principal discovery and property expansion

Use an authenticated PROPFIND for DAV:current-user-principal and
DAV:principal-collection-set. The directory is at `/api/v1/principals/` relative
to the configured service prefix. Only visible principals participate in
property discovery and display-name search. Membership is read for each
request. The principal collection supports principal-match with DAV:self.
Reports on a resource support DAV:expand-property and
DAV:acl-principal-prop-set. Nested properties resolve within the configured
origin and the authorized resource tree. External references never trigger
an HTTP request. Expansion has a 16-level nesting bound and a 10,000-response
work bound in addition to the shared XML response budget.

## Sharing folders

The owner replaces the direct grant list with ACL on a folder. Submit up to
1,000 DAV:ace entries under DAV:acl, one per distinct user or group. Each
DAV:principal contains its principal URL in DAV:href. Use DAV:grant with
DAV:read and optionally DAV:write. Remove explicit grants with an empty
DAV:acl. The protected owner entry remains. Use the administration page
to create groups or change membership with a recent passkey verification.

Recipients request GET /api/v1/shares with DAV authentication and open the
returned DAV href. Each mount is rooted at the granted folder ID. The grant
applies to its descendants. Use a writable mount to edit shared files. Paths,
SEARCH scopes and COPY or MOVE destinations are confined to the same mount.
History, trash and tus use the owner's personal namespace. Locks belong to
the authenticated user. Writes use the owner's storage quota and publication
rechecks the grant after the body has streamed. Removing a subtree cancels
its direct grants. Restoring a subtree does not recreate those grants.

Shared synchronization tokens are specific to the account, root and access
generation. Checkpoints expire after 30 days of inactivity. Continuation
pages retain the underlying 24-hour bound. After a grant or membership
change, discard rejected tokens and start a fresh listing.

## HTTPS, application credentials and OAuth

The default loopback listener is for a trusted HTTPS reverse proxy.
For a TLS connection to Tomcat use the bundled tls.yaml overlay. Use a
DNS hostname for BUSYSTACK_PUBLIC_BASE_URL. Set the following absolute
paths in the operator's private environment and use
`COMPOSE_FILE=compose.yaml:tls.yaml` for all deployment commands.

| Setting | Value |
| --- | --- |
| BUSYSTACK_TLS_KEY_STORE | PKCS12 containing the private key and certificate chain for the public hostname |
| BUSYSTACK_TLS_PASSWORD_FILE | Separate password file without a trailing newline |
| BUSYSTACK_TLS_CA | PEM trust bundle for the readiness check |
| BUSYSTACK_DAV_DIGEST_ENABLED | Set to true to offer SHA-256 Digest, disabled by default |

Mount files read-only for UID 10001. Keep keys and secrets outside the
bundle, with directory traversal limited to operators. The health check
verifies the hostname and trust chain. Keep a private upstream connection
and preserve the exact encoded path, prefix and query string through the
proxy. Never rewrite a Digest request target. Use one Digest instance.
The verifier is equivalent to a credential for its realm. Protect database
access and backups accordingly. Basic credentials use the account name and
a separate application password. Digest uses the generated per-device login
and secret. Issue them after MFA and revoke them separately on the account
page. A human login password cannot authenticate DAV.

Register public clients at /admin/oauth-clients using a stable client ID,
name and exact redirect URIs. Use authorization code with S256 PKCE,
unpredictable state, scope `dav` and explicit consent at /oauth2/authorize.
Exchange the code at /oauth2/token with client_id, redirect_uri, code and
code_verifier. Use the opaque access token as Bearer on this service only.
It lasts ten minutes and is bound to the configured public URL plus /dav.
Serialize refresh requests, replacing the stored pair atomically. Each
rotation invalidates the old access token. A spent refresh token invalidates
the family. Sign in again after an ambiguous response or after thirty days.
Use /oauth-grants to revoke access and /admin/audit to review the last 100
security events after recent MFA. Neither scope nor registration grants
administrative rights. For an issuer under /team map
`/.well-known/oauth-authorization-server/team` at the HTTPS proxy to
`/team/.well-known/oauth-authorization-server`. Use configured values
for other prefixes. Do not derive the issuer from request headers.

## Optional upstream identity

The second browser phase starts a disposable Keycloak 26.8.4 realm with a
different DNS name, trusted test CA and randomly generated users and secrets.
The realm fixture is generated by qualification/keycloak/configure.py.
It keeps the packaged service, database and HTTPS path from the standalone
phase and then restarts the application while the provider is stopped.

For an installation that needs OIDC, register a confidential authorization
code client with S256 PKCE and one exact redirect URI formed by appending
`/login/oauth2/code/upstream` to BUSYSTACK_PUBLIC_BASE_URL. Enable
`busystack.oidc.enabled` explicitly, set `busystack.oidc.issuer` to the
provider's exact HTTPS realm issuer, and set `busystack.oidc.client-id`.
Supply `busystack.oidc.client-secret` in the private configuration tree
mounted at /run/secrets. Configure the indexed `busystack.oidc.allowed-users`
list with subject, username and display-name for each permitted new user.
Names and email do not select existing accounts. Keep the allowlist empty
if only explicit linking should be available. No realm role grants local
administration.

A signed-in user with recent local MFA can link from Security. The link
retains the account ID and existing passkeys, removes local password
sign-in and revokes earlier access. The server discards upstream tokens.
Provider logout or disablement does not push an immediate revocation here.
Set `busystack.oidc.maximum-authentication-age` from PT1M to PT24H
(default PT24H, fixture PT5M). Linked and provisioned accounts need fresh
upstream authentication after that interval. During an outage independent
local accounts remain available. Use local account disabling for immediate
local revocation. Restore or recover the exact issuer and subject before
using the external account recovery procedure.

## Resuming downloads and releasing locks

Use a strong ETag from the same file revision for If-Range. Several revisions
can share one Last-Modified second. A date, a weak tag or a stale revision
therefore causes a full response. Replace the local partial copy on HTTP 200.

A recipient who retains read access can release a lock they created with
its Lock-Token after a write grant is removed. The protected owner grant
also permits unlocking by token. A write grant alone never permits releasing
another user's lock.

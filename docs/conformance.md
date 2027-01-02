# WebDAV implementation and test matrix

This tracks the development candidate. A row maps an obligation to a test
and describes its scope. Use the CI run for the exact commit as the pass
record. The archive identifies the exact common library, application and backend.

Run `./mvnw clean verify` with the staged common repository as described in
the README. `FileTreeIT` runs an HTTPS server at /team with
PostgreSQL 18.6 and local application credentials. GarageIT inherits these tests using the pinned S3 fixture.
The separate package tests load the built image. The browser fixture uses
a trusted test CA, Chromium, virtual WebAuthn and a single TLS connector.
For each fresh Compose project the browser runner starts without a provider,
then adds the pinned Keycloak realm. CI runs it at the HTTPS origin root,
directly at /team and through nginx at /team. The proxy verifies the upstream
TLS chain and name, preserves the request URI and sets a fixed Host header.
The root and proxy jobs require exact issuer, authorization and token URLs.
File clients configure the application DAV root explicitly.
All three check absolute current-user-principal hrefs and run the browser,
device credential, local PKCE and real-provider scenarios independently.
The replica and litmus fixtures run on the direct /team deployment.

## Shared requirements

| Reference and decision | Implementation and observable result | Executable evidence |
| --- | --- | --- |
| [RFC 9110 §§8,13](https://www.rfc-editor.org/rfc/rfc9110), [RFC 4918 §10.4](https://www.rfc-editor.org/rfc/rfc4918#section-10.4) | FilesController, HttpConditions and DavIf evaluate validators and token conditions. A stale write returns 412 without publication. | streamConditionLockAndRetainedQuota |
| RFC 4918 §§8,9.1,9.2,13,14 | FilesController, DavXml and PropertyUpdate handle namespace-qualified properties, ordered changes and per-property failures. A protected update rolls back sibling changes. | deadPropertyAtomicityAndSyncRetryAfterMove |
| [RFC 4918 §15.1](https://www.rfc-editor.org/rfc/rfc4918#section-15.1), [RFC 5323 §5.10](https://www.rfc-editor.org/rfc/rfc5323#section-5.10) | V8 records creation on new file and folder nodes. FilesController returns protected creationdate in UTC. PUT, MOVE and trash restoration preserve the node. COPY creates a new timestamp. BasicSearch and sync use the node time independently of the current revision. V7 nodes have no recorded time and return property status 404. | creationTimeFollowsIdentityAcrossWritesMovesCopiesSearchAndSync |
| [RFC 5689 §3](https://www.rfc-editor.org/rfc/rfc5689#section-3) | ExtendedMkcol applies ordered set operations atomically. A bad property prevents creation. OPTIONS includes extended-mkcol. | extendedCollectionCreationCommitsAllPropertiesOrNone |
| [RFC 3744 §§3–9](https://www.rfc-editor.org/rfc/rfc3744), [RFC 5397 §3](https://www.rfc-editor.org/rfc/rfc5397#section-3) | PrincipalDirectory, DavAcl and FileAccess resolve current user, visible principals, owner and group grants. Unreadable resources give 404. The supported ACL subset is positive grants with protected owner. | sharedFolderBoundsSearchWritesLockOwnershipAndPagedTokens |
| [RFC 3744 §9.3](https://datatracker.ietf.org/doc/html/rfc3744#section-9.3) | PrincipalDirectory.MemberMatch and FilesController traverse authorized collection members, excluding the target itself. A reader matching current-user-principal differs from the owner. Depth is 0 or omitted. Access after revocation returns 404. | sharedFolderBoundsSearchWritesLockOwnershipAndPagedTokens, common IdentityMigrationsIT.memberMatchesUseLocalPrincipalPropertiesAndReturnTheGroupItself |
| [RFC 3253 §3.8](https://www.rfc-editor.org/rfc/rfc3253#section-3.8), RFC 3744 §9 | ExpandProperty and PrincipalDirectory restrict expansion to local authorized hrefs. Principal search requires Depth 0. | expandsOnlyAuthorizedHrefsAndRestrictsPrincipalSearch |
| [RFC 6578 §§2–3](https://www.rfc-editor.org/rfc/rfc6578) | SyncWindow and FileTree fix the through revision across retries. 207 includes a 507 response when another page is needed. Revoked readers cannot resume. | deadPropertyAtomicityAndSyncRetryAfterMove, sharedFolderBoundsSearchWritesLockOwnershipAndPagedTokens |
| RFC 4918 §20.1, [RFC 7616 §§3,5](https://www.rfc-editor.org/rfc/rfc7616), [RFC 7617 §2](https://www.rfc-editor.org/rfc/rfc7617#section-2) | The current Digest profile uses RFC 7616, which obsoletes RFC 2617. DavDigest requires explicit enablement on HTTPS with separate SHA-256 credentials. Basic uses its own application secret. No MD5. Nonce state is process-local. | qualification/browser/passkeys.mjs, common DavDigestIT and SpringDigestIT |
| [RFC 6749 §4.1](https://www.rfc-editor.org/rfc/rfc6749#section-4.1), [RFC 7636 §4](https://www.rfc-editor.org/rfc/rfc7636#section-4), [RFC 9700 §4.14](https://www.rfc-editor.org/rfc/rfc9700#section-4.14) | OAuthConfiguration, OAuthManagementController and RefreshFamilyStore handle consent, code exchange, replacement of both tokens and grant revocation. Independently issued Basic and Digest access remains available. | authorizeNativeClient in qualification/browser/passkeys.mjs |
| Local and optional upstream sign-in | AccountHome and common identity services require local MFA, preserve the linked UUID, revoke previous credentials and check federation freshness. Browser cookies alone cannot authorize DAV. | scripts/verify-browser.sh and qualification/browser/passkeys.mjs |

## File service

| Reference and decision | Implementation and observable result | FileTreeIT and GarageIT method |
| --- | --- | --- |
| RFC 9110 §§13–15 | FilesController uses bounded streaming, long lengths and single byte ranges. If-Range mismatch returns the complete representation. A start beyond the end gives 416. | streamConditionLockAndRetainedQuota, streamAcrossSignedIntegerBoundaryAndVerifyFullRepresentation |
| RFC 4918 §§6,7,9.8–9.11 | FileTree evaluates source, destination, overwrite and lock requirements. A new lock on an unmapped URI creates an empty file. Missing required tokens prevent publication. | copyMoveAndUnmappedLockRespectNamespaceAndQuota, indirectRefreshKeepsTheRootAndOverwriteCanReplaceACollection, streamConditionLockAndRetainedQuota |
| RFC 4918 §§6.6,9.10.2–3,10.7 | FileTree grants finite lock lifetimes, ignores Depth on refresh and rejects overflow. FilesController returns the accepted Timeout and lockdiscovery. A blocked descendant returns 207 with its 423 and the parent's 424 without partially locking siblings. | recursiveLockFailureNamesTheBlockedMemberAndDoesNotLockSiblings |
| [RFC 4331 §§3–6](https://www.rfc-editor.org/rfc/rfc4331) | FileTree accounts for retained versions, trash and pending reservations. Logical copies accrue separate charges. | streamConditionLockAndRetainedQuota, historyRestoreAndTrashPurgeKeepCopiesAlive |
| [RFC 5323 §§2–5](https://www.rfc-editor.org/rfc/rfc5323) | BasicSearch exposes a fixed searchable vocabulary, parameterized single-scope comparisons, boolean operators, LIKE, sorting and result limits. The arbiter returns 507 in a 207 for truncation. | schemaScopedOrderingAndTruncationDoNotLeakOtherAccounts, searchAgreesWithPropfindOnDefinedPropertiesAndOrdersBoundComparisons, sharedFolderBoundsSearchWritesLockOwnershipAndPagedTokens |
| [tus 1.0.0](https://tus.io/protocols/resumable-upload) | Uploads uses exclusive offset updates, immutable segments and explicit conditional publication. A competing offset fails. Destination changes preserve the completed upload for a bounded retry. | durableOffsetsConcurrentPatchAndSeparateConditionalPublication |
| [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) and bundled OpenAPI | RetentionController and Uploads implement versioned product APIs. Restoring a previous file creates another revision. Trash is absent from the DAV tree. | historyRestoreAndTrashPurgeKeepCopiesAlive, durableOffsetsConcurrentPatchAndSeparateConditionalPublication |

## SEARCH discovery and evaluation

The following decisions apply to [RFC 5323](https://datatracker.ietf.org/doc/html/rfc5323)
on the same FileTreeIT and GarageIT deployments. SEARCH uses the authenticated
mount or personal resource tree for both the arbiter and scope.

| Sections | Implementation and observable behavior | Test methods |
| --- | --- | --- |
| §§2.1–2.2, 4 | FilesController processes both XML media types, returns 415 for an unsupported format and rejects an unknown grammar with search-grammar-supported. BasicSearch returns the query schema for an authorized scope. | schemaScopedOrderingAndTruncationDoNotLeakOtherAccounts, searchAgreesWithPropfindOnDefinedPropertiesAndOrdersBoundComparisons |
| §§2.3–2.4, 5.17 | FileTree sorts before limiting, returns a propstat per match and appends a 507 response for the arbiter when truncated. A request with no matches returns an empty multistatus. A missing or inaccessible scope gives search-scope-valid without revealing a different account. FilesController sets Cache-Control no-store. | schemaScopedOrderingAndTruncationDoNotLeakOtherAccounts, searchUsesThreeValuedPredicatesAndPreservesLiteralWhitespace |
| §3 and [RFC 3253 §3.1.3](https://datatracker.ietf.org/doc/html/rfc3253#section-3.1.3) | FileProperties supplies method names to OPTIONS and supported-method-set. Both files and directories are arbiters. DASL names the same grammar as supported-query-grammar-set. Unmapped targets do not advertise SEARCH. Both properties are protected and explicitly selected. | searchArbitersDiscoverTheSameMethodsAndGrammarOverOptionsAndPropfind |
| §§5.1–5.4 | BasicSearch accepts select prop or allprop and a single scope. Empty and relative hrefs use the arbiter. Depth 0, 1 and infinity are bounded by the resource tree. Multiple scopes give search-multiple-scope-supported. Version-controlled-resource expansion is unavailable. | schemaScopedOrderingAndTruncationDoNotLeakOtherAccounts, searchAgreesWithPropfindOnDefinedPropertiesAndOrdersBoundComparisons, sharedFolderBoundsSearchWritesLockOwnershipAndPagedTokens |
| §§5.5, 5.7–5.10, Appendix A | A comparison with an undefined field is UNKNOWN. SQL AND, OR and NOT preserve that result. Only TRUE selects a row. BasicSearch binds literals, preserves whitespace and compares byte counts as integers. It parses creationdate and getlastmodified as offset date-times. | searchUsesThreeValuedPredicatesAndPreservesLiteralWhitespace, searchAgreesWithPropfindOnDefinedPropertiesAndOrdersBoundComparisons |
| §§5.6, 5.13–5.15 | FileTree uses the supplied key order with ascending by default and nulls first in ascending order. is-collection, is-defined and the optional like operator are supported. The latter applies to strings with escaped pattern characters. Empty and missing dead values differ. | searchAgreesWithPropfindOnDefinedPropertiesAndOrdersBoundComparisons, schemaScopedOrderingAndTruncationDoNotLeakOtherAccounts |
| §§5.11–5.12, 5.16, 5.18–5.19 | Typed literals, language tests, contains and caseless matching are optional and unavailable. Unsupported operators produce 422. The schema lists like as its optional operator. Only six fields are searchable and sortable. | searchUsesThreeValuedPredicatesAndPreservesLiteralWhitespace, schemaScopedOrderingAndTruncationDoNotLeakOtherAccounts |
| §7 | FileAccess restricts the mount before scope evaluation. Names and result counts do not include another account or private siblings. | sharedFolderBoundsSearchWritesLockOwnershipAndPagedTokens |

## Recovery of an installed service

The root HTTPS browser job creates a file and a namespaced property through
DAV. It stops the source application, backs it up, restores into a second
Compose project and checks the rotated recovery epoch and absence of
active accounts, credentials, sessions and OAuth authorizations. It
recovers two identities offline and reconnects the same Keycloak service
to the isolated project. The recovered browser scenario enrolls new
passkeys, checks exact content and properties with new credentials and
requires pre-restore credentials to remain invalid. The second identity
must still be unable to read the first identity's private resource.
This browser scenario uses the filesystem. The separate Garage test checks
the database and retained S3 objects after restore.

## Database upgrade

FileMigrationIT starts PostgreSQL 18.6 with common and WebDAV V1 through V7
and an existing owner's root folder. A conflicting fixture index makes the
last statement of V8 fail. The test requires rollback of the added column
and no V8 history entry. After removing only the fixture index it retries
through the production migration strategy, compares the earlier checksums,
verifies the same root UUID with unknown creation time and confirms that
a new folder's recorded timestamp survives another migration and validation.

## Qualification boundary

purgeAndCleanupProtectAnOpenStreamThroughLeaseRenewal pauses a 32 MiB
download while an independent client request deletes and purges the resource.
It compares the received digest before checking eventual cleanup on each
backend. GarageIT.cleanupRecoversAnUnrecordedMultipartIdWithoutTouchingAnotherUpload
tests exact-key cleanup of an incomplete provider upload.

The ordinary litmus suites in qualification/litmus exercise the packaged
HTTPS endpoint separately. Basic, copymove, props and locks connect over
TLS directly. The upstream http suite requires a raw socket for expect100,
so http_tls.py forwards bytes from a temporary loopback port over a verified
TLS connection. The adapter parses no requests and generates no responses.
The script treats a skipped case or failed suite
as a failure. No network traces or device files belong in CI artifacts.

Run scripts/verify-package.sh for filesystem recovery and
scripts/verify-storage.sh --verify-package for two isolated Garage instances.
Both require a stopped source application during backup. They check retained
and current data, grants, properties and credential invalidation.

[Run 52752891090](https://github.com/busystack/webdav-server/actions/runs/52752891090)
measured one application process, one PostgreSQL instance and local Docker
storage, with a 256 MiB heap and a 2,147,483,703 byte sparse source. The
filesystem took 14.906 s for PUT and 5.491 s for the range and full GET.
Garage took 16.284 s and 5.865 s respectively. Both downloads matched the
source SHA-256. These single-run measurements include client overhead.
The independent litmus stage passed 106 ordinary cases with no skips,
including 16 basic, 13 copymove, 33 props, 40 locks and 4 http cases.
The same run passed 13 filesystem and 14 Garage integration tests and
two-process recovery on a shared filesystem volume.

qualification/storage/replicas.py exercises shared storage, writer and quota
races, durable locks and interrupted publication over HTTPS. The transition
table below identifies the scope of each storage check. Keep a single Digest
instance. Automatic
failover, DeltaV and binding methods are outside the advertised service.

## Publication and protocol regression coverage

[The requirements table](requirements.tsv) maps focused assertions to the code that
enforces each rule. An implemented row identifies an executable check. Consult
the workflow for the exact revision, staged common digest and outcome.
The mappings distinguish local implementation from execution on a particular
source and artifact. A release decision requires those execution records.

During streaming the service releases the database transaction. Publication
locks both accounts in UUID order and checks the writer's external policy and
credential as well as the owner's eligibility. The direct browser fixture uses
a disposable Keycloak user and observes the reservation before aging the
writer's upstream proof. It blocks the first segment read during personal tus
assembly and verifies that a later retry works after restoring the proof.

The server rolls back a recursive transfer on the first failed member. This
preserves the original namespace and prevents a partially replaced destination.
The 207 identifies the failed URL and its status. Recursive LOCK also reports
the dependent collection with 424, as required by its different semantics.

## Durable state and interruption points

These boundaries describe the required state **immediately before and after**
each transition. Every row spans both backends unless the operation names a
backend. PostgreSQL is the authority for references, revision order, sharing and
reservations. A visible storage key by itself confers no permission to read.
A test name identifies where to inspect the assertion. The qualification
archive records which checks ran on a given source and artifact. A design
invariant alone supplies no crash-test evidence.

| Operation and implementation | Stop before transition | Stop after transition and safe retry | Check |
| --- | --- | --- | --- |
| FileAccess.open, FileTree.root and checkPublication | No object or charge | Locked actor, owner and mount checked. A failed ticket transaction rolls back all effects. | streamedSharedPutRevalidatesTheWriterAfterStaging |
| FileTree.prepare and reserve | Uncommitted quota and staging row disappear together | One STAGING row owns its exact charge. The original path, version and parent remain authoritative. | interruptedPostgresCommitPreservesOldBytesHistoryAndIndependentReservations |
| Unknown-length PUT block charge | Previous staged size stands | Committed bytes and reservation grow by exactly one chunk. A later failure releases this key's accumulated bytes. | qualification/storage/replicas.py |
| FileTree.protectStage and writeStage | No writer can publish without its committed key | The lease blocks collection. A late completion missing its lease leaves a cleanup marker and fails. | cleanupCannotRetireAWriterWaitingForItsFirstFullBlock, lateCompletionAfterLossOfWriterLeaseRequeuesTheExactKey |
| LocalBlobs.write create and block writes | No directory entry | Only a private UUID.part can be incomplete. Short input, capacity loss or an I/O error prevents publication. | scripts/verify-package.sh DiskPressure, qualification/storage/checkpoints.py filesystem |
| Local file force | The staging file may be incomplete or volatile | Data has been forced, with no visible database version yet. | qualification/storage/checkpoints.py filesystem |
| Hard-link creation | Only the private temporary entry exists | The immutable UUID and temporary entry can coexist. A collision never replaces the original file. | scripts/verify-package.sh DiskPressure, qualification/storage/checkpoints.py filesystem |
| Temporary unlink and directory force | Either directory entry may require cleanup | No publication starts before the directory force returns. Cleanup retries both names and forces the directory. | scripts/verify-package.sh DiskPressure, qualification/storage/checkpoints.py filesystem |
| S3 empty-object conditional PUT | No bytes published | The immutable key still requires length and SHA-256 verification. | GarageIT.streamConditionLockAndRetainedQuota and qualification/storage/checkpoints.py garage |
| S3 CreateMultipartUpload | A database staging row already owns the key | Even if the caller loses the upload ID, cleanup lists multipart uploads by exact key. | cleanupRecoversAnUnrecordedMultipartIdWithoutTouchingAnotherUpload, qualification/storage/checkpoints.py garage |
| S3 UploadPart | Only previously uploaded parts may exist | No partial object is published. In-process failure attempts abort. Crash cleanup and the bucket expiry policy cover unrecorded uploads. | GarageIT.streamConditionLockAndRetainedQuota and qualification/storage/checkpoints.py garage |
| S3 CompleteMultipartUpload and abort | Parts can still require abort | An uncertain outcome may leave either parts or a whole private object. Reap both forms against the same key. | cleanupRecoversAnUnrecordedMultipartIdWithoutTouchingAnotherUpload, qualification/storage/checkpoints.py garage |
| S3 verification GET | No database publication | Length and SHA-256 must match the submitted stream. ETags have no role in this comparison. | GarageIT.streamConditionLockAndRetainedQuota and qualification/storage/checkpoints.py garage |
| tus creation and claim | No advanced offset | One owner and lease per upload, with a 15-minute reclaim window and fixed one-day deadline. Active competitors receive 409. | durableOffsetsConcurrentPatchAndSeparateConditionalPublication |
| PATCH staging | A fresh segment owns zero bytes of reservation | Its content remains private until the segment and new offset commit together. | cleanupCannotRetireAWriterWaitingForItsFirstFullBlock |
| PATCH offset commit | An uncommitted offset rolls back. The caller queries HEAD before retrying. | A lost reply cannot orphan the committed segment. Uploads.failed waits on the upload row and checks the durable segment independently of lease ownership. | acknowledgedSegmentSurvivesLostCommitReplyAndRetry |
| tus publication assembly | The original reservation and segments remain private | The new key is initially uncharged. Every segment must supply its stored length and digest. Failure discards only the assembly key. | durableOffsetsConcurrentPatchAndSeparateConditionalPublication, damagedSegmentsCannotPublishOrReleaseAnotherReservation, qualification/storage/freshness.py |
| Final ticket, condition, ACL and lock checks | No effects committed | All effects still roll back until the common publication transaction commits. Concurrent replacement, revocation or lock acquisition rejects publication. | streamedSharedPutRevalidatesTheWriterAfterStaging, competingBindingsAndRestorationFenceInterruptedPuts, qualification/storage/replicas.py |
| Publication transfer, version, current pointer, quota and sync revision | The old representation, charge, ETag and token remain authoritative | The transaction makes all changes visible together. A lost response requires checking GET or HEAD and an appropriate validator before retry. | interruptedPostgresCommitPreservesOldBytesHistoryAndIndependentReservations |
| tus forget, termination and expiry | The ticket owns the reservation | Exactly one STAGING to CLEANUP transition releases outstanding bytes. Published content survives duplicate compensation. Segment deadlines make private content reclaimable. | acknowledgedSegmentSurvivesLostCommitReplyAndRetry |
| COPY, MOVE, overwrite and recursive DELETE | Any rejected member rolls back every binding, lock and charge | COPY creates a separately charged reference. MOVE and restoration track the new URL dates and DELETE keeps retained versions. | recursiveFailureNamesDeepestMemberAndRollsBackTheEntireTransfer, namespaceReplacementRefreshesDatesWithoutChangingStoredRevisionHistory |
| Version and trash restoration | The previous version or trash entry remains | New references and changes commit with the corresponding charge. | historyRestoreAndTrashPurgeKeepCopiesAlive |
| Download selection and pin | A concurrent purge can prevent selection | The lease protects the selected object across response streaming and scanning. Active processes renew only their own leases. A failed read before commitment clears buffered content and returns 503. A later failure interrupts the advertised transfer. | purgeAndCleanupProtectAnOpenStreamThroughLeaseRenewal, missingOrTruncatedContentCannotLookLikeASuccessfulDownload |
| Purge and release | Every retained reference stays charged | Only unreferenced keys become eligible. An independent copy still pins its object. | historyRestoreAndTrashPurgeKeepCopiesAlive |
| Lease expiration and physical GC | An unexpired reader or writer blocks removal | Crashed streams cease renewal. A stale marker may be retried even if removal already succeeded. | readLeaseProtectsPurgedContentAndCleanupReplaysAfterPhysicalRemoval, qualification/storage/checkpoints.py |
| Collector acknowledgment | A timeout retains the durable retry marker | Deletion compares the PostgreSQL row version so a requeued late writer cannot lose its retry. | lateCompletionAfterLossOfWriterLeaseRequeuesTheExactKey |
| Retirement receipt and key fence | Failed initial deletion or database rollback retains the original cleanup marker | V12 atomically reserves the exact removed UUID for a second pass in 48 hours. A premature registration fails. A late producer can still requeue immediate cleanup. | delayedProviderWriteAfterSuccessfulDeleteGetsOneDurableRecheck, lateCompletionAfterLossOfWriterLeaseRequeuesTheExactKey |
| Delayed exact-key sweep | Workers claim one due UUID with a committed retry deadline before storage I/O. Existing registrations and segments take priority. | A second successful exact-key removal clears the receipt. A failure or lost acknowledgement leaves it retryable. A fresh restored destination clears stale receipts transactionally. | delayedProviderWriteAfterSuccessfulDeleteGetsOneDurableRecheck, staleRechecksCannotRemoveHistoryPublishedBytesOrInProgressSegments, cleanupRecoversAnUnrecordedMultipartIdWithoutTouchingAnotherUpload, scripts/verify-package.sh |
| Quiesced dump and tar creation | Applications on all hosts must be stopped. A partial file is insufficient for restore. | Only the validated ordered PUBLISHED inventory is exported, excluding unfinished uploads. | scripts/verify-package.sh |
| DB restore, manifest validation, credential invalidation | A producer failure or mismatch closes the transaction without COMMIT | Pending changes remain private while both archives, lengths, hashes, references and logical quota are checked. | scripts/verify-package.sh |
| Isolated filesystem extraction or S3 upload and verification | No recovery transaction has committed. Reject a destination with completed keys or outstanding multipart uploads. | Any incomplete or uncertain target stays offline. Retry with fresh volumes or a fresh bucket. | scripts/verify-package.sh, scripts/verify-storage.sh --verify-package |
| Restore COMMIT | Connection loss rolls back before commit | Credentials, sessions, locks, tokens and reservations are retired together. Only offline verification and recovery can re-enable users. | scripts/verify-package.sh, scripts/verify-browser.sh |

V12's migration comment describes the original locking scheme. The
current service takes the row lock only in a short, committed claim. The
unique-key fence remains in force while the provider handles the delete.
The claim's PostgreSQL row version guards acknowledgement so that an old
worker cannot clear a newer claim. The second-pass test forces a receipt
failure only after observing a claim from a different transaction.

The checkpoint fixture applies SIGKILL and EIO to the individual filesystem
force, hard-link and unlink calls. The next call is the observation point
after the preceding one. It also stops a worker after a successful directory
force and before acknowledgment. For Garage the fixture suspends an individual
signed operation before forwarding it or after a successful upstream reply
and kills the client process. It checks the exact bytes and multipart part
sizes through a separate SDK client, including both sides of an abort, a
completed object GET and a delete. These are storage boundary observations.
The separate HTTPS, real PostgreSQL and packaged replica checks establish
which state is visible through the service before and after transaction
interruption. Use the invocation and prerequisites in the README.

### Resource and privilege coverage

FileAccess models a protected owner with all supported privileges. Folders
can be shared through an ordered direct or group grant. A recipient gets
read, or read and write. The six abstract leaves describe these aggregates.
Neither the leaf names nor a grant of unlock or ACL administration alone
can be used to widen the coarse sharing model. LOCK ownership and the owner's
separate unlock capability remain independent of write authorization.
The independent hierarchy fixture checks both resource kinds through both
namespaces and compares every child and abstract marker.

A mounted sync cursor identifies an issued internal token, the recipient,
the mount and its access epoch. Replaying a page checks that a historical
member still resolves under the same parent and name before looking up
current properties. A member moved outside the mount causes a fresh-sync
error. The ordinary incremental feed still returns a tombstone without
disclosing the new location. The account-disable and recovery triggers
remove affected checkpoints even if the same revision number recurs.

## File profile and independent acceptance

The scope of the file profile is the authenticated personal tree and each
visible shared folder. RFC 4918 classes 1, 2 and 3 cover these trees.
An OPTIONS response describes the methods implemented at that kind of
resource. Effective privileges still govern each invocation. An unrelated
account sees its own personal tree. An unknown mount returns 404. The
separate read-only directory advertises access-control and implements
OPTIONS, PROPFIND and REPORT. It offers no file authoring, sync or locks.

| Resource type | Expected behavior | Independent check |
| --- | --- | --- |
| Personal root | ACL, authoring of children, locks, SEARCH and sync. The root has no parent to unbind and cannot move outside the account. | optionsClassesAndMethodsAreExactPerResourceAndMount |
| Mounted root | Shared children and inherited access. Editing the owner ACL and detaching the root are unavailable. | writeAggregateIsCompleteAndOnlyConcreteGrantsAuthorizeWrites |
| Descendant collection | COPY Depth 0 or infinity. MOVE and DELETE cover the subtree. PROPFIND accepts 0 and 1. | recursiveTransferChecksSourceValidatorsOnEveryIncludedMember |
| File | GET, HEAD and PUT agree with live properties. The service has no language negotiation. An unknown or unused language property is absent. | typedXmlRequestsRejectMixedProtocolTextAndHonorCharsetAndExtensions |
| Unmapped immediate child | OPTIONS, PUT, MKCOL and LOCK. LOCK creates an ordinary zero-byte file with a lease. | classThreeEmptyLocksPreserveOwnersAndOnlyExplicitRefreshChangesExpiry |
| Existing principal | Search and expansion use the visibility of the current account. Related lookups share a database snapshot. | expandsOnlyAuthorizedHrefsAndRestrictsPrincipalSearch |
| API uploads, history, trash and account management | These endpoints retain their own method, representation and authentication contracts. They never acquire DAV capability tokens from the file tree. | durableOffsetsConcurrentPatchAndSeparateConditionalPublication and historyRestoreAndTrashPurgeKeepCopiesAlive |

### Changes from RFC 2518

The [RFC 4918 Appendix F](https://www.rfc-editor.org/rfc/rfc4918#appendix-F)
checks below supplement the method rows in requirements.tsv.

* The namespace checks cover both simple-reference forms on input. Each
  multistatus uses absolute canonical response hrefs. Generated destination
  names are checked under the owner and mount locks. The server never treats
  a nested path failure as an overlong request target.
* The property fixture uses a separate namespace-aware DOM reader and
  independent lists of expected names. It checks inherited and reset
  language, whitespace, QNames, arbitrary mixed data, the UTF-16 BOM,
  empty-body allprop, include, propname and explicit unknown properties.
  COPY and MOVE reject the obsolete propertybehavior body. A user-set
  displayname follows the resource. An unset label falls back to the stored
  member name for both the personal and mounted URLs.
* Failure checks cover authorization before conditions, a single conditional
  field containing multiple alternatives, direct and descendant HTTP
  validators, method-specific status codes, atomic error responses and
  expired tokens. File namespace methods other than GET and HEAD return
  no-store. The GET date and property use the same IMF-fixdate value.
* The lock fixture distinguishes a lock creator from the opaque DAV:owner
  value. A successful refresh extends only the named lock and returns all
  covering locks. Parent scopes follow membership, source locks are never
  copied, and a removed lock root discharges the corresponding lease.
  Shared grants receive distinct token URNs. Only an explicit refresh can
  extend a lease.

The application provides RFC 7616 SHA-256 Digest on the TLS connector.
independentDigestClientAndBasicSeeTheSameAuthorizedProperties invokes curl
over the fixture CA and compares its authenticated result with a separate
Basic request. The installed browser fixture also checks OPTIONS for each
credential type. The replica fixture exercises Basic with Digest disabled
on the secondary process. The profile describes application support even
when an operator disables one credential mechanism.

### Applicability and errata

* [Verified EID 7306](https://www.rfc-editor.org/errata/eid7306) corrects the
  HTTP range grammar. Accept optional space and horizontal tab after the
  equals sign. Reject whitespace inside the positions. RFC 9110 §14.1.2
  also makes a positive suffix satisfiable on an empty file. No valid last
  byte exists for Content-Range on that file, so §14.2 allows sending the
  full empty representation with 200. A zero suffix and any first position
  outside the selected representation still return 416.
* [Verified EID 1068](https://www.rfc-editor.org/errata/eid1068) concerns
  a continued If field in an example. One field with multiple tagged lists
  is tested as distinct from two separate headers. [EID 1430](https://www.rfc-editor.org/errata/eid1430)
  restores the MKCOL obligation. [EID 1519](https://www.rfc-editor.org/errata/eid1519)
  limits the response-prefix rule to multistatus. The service applies an
  additional origin and authorized-root check to Destination.
* Held EIDs 1207, 1371 and 1635 clarify a lock-root URL, property update
  instructions and membership respectively. Reported EIDs 4431, 4435 and
  4440 are tracked separately from verified corrections. This profile uses
  the §15 live-property definitions, 404 for a missing COPY source, and
  replacement at the exact Destination URL rather than appending a name.
* The service never produces a redirect within a multistatus. The §13.2
  redirect location rule therefore has no active sender case. Client-only
  rules about retries, user interaction, proxies and redirect handling
  apply to the independent clients. No legacy lock-null behavior or
  opaquelocktoken generation is selected. POST has no generic file action.
  The query profile exposes only its installed search operators.
* Group-based authorization and direct grants have the same coarse roles.
  The ACL forbids inversion and denial, so deny ordering and deny conflicts
  cannot arise. No mutable mandatory-principal list is configured. The
  protected owner remains in place after replacement. A disabled account
  is never returned as a searchable principal. A referenced but unavailable
  principal receives an individual 404 in an ACL principal report.

## Verified text storage

For the ASVS Level 2 file-type profile, the [deployment settings](../README.md#upload-profiles)
combine a strict text-only type policy and mandatory ClamAV on every
serving replica. The default opaque setting preserves arbitrary byte storage.
The two deployments have different file acceptance contracts.

| Boundary | Before | After | Check |
| --- | --- | --- | --- |
| UploadPolicy.admit | No content allocation | A .txt name, optional plain UTF-8 type and size passed preflight. No file type has yet been certified. | TypedUploadIT and TypedGarageIT |
| FileTree.writeFinal | Private staged key pinned by writer | Full readback verifies UTF-8 and SHA-256. The marker alone does not publish the staging key. | segmentBoundariesDoNotAuthorizeIncompleteOrMislabelledContent |
| Final publication | An unverified key cannot pass the typed UPDATE predicate | An immutable published key carries its validation state with every retained reference. | onlyVerifiedTextCanBePublishedRenamedCopiedOrRestored |
| COPY, MOVE and restoration | Name and immutable marker checked under the owner lock | Ineligible legacy content fails the transaction. The prior mapping and quota remain unchanged. | onlyVerifiedTextCanBePublishedRenamedCopiedOrRestored |
| Download | Current visibility and validation state precede the lease | The scanner sees the full pinned object even for partial responses. | DownloadScannerTest.rangeRequiresCleanVerdictOverEntireObject |

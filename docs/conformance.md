# WebDAV implementation and test matrix

This tracks the development candidate. A row maps an obligation to a test
and describes its scope. Use the CI run for the exact commit as the pass
record. Missing rows and partial coverage remain open for release review.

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
races, durable locks and interrupted publication over HTTPS. Further evidence
is needed for every transfer and cleanup boundary, expiry, all SEARCH
grammar and ACL rules, Class 3, and the complete
normative and errata review. Keep a single Digest instance. Automatic
failover, DeltaV and binding methods are outside the advertised service.

## Publication and protocol regression coverage

[The requirements table](requirements.tsv) maps focused assertions to the code that
enforces each rule. An implemented row identifies an executable check. Consult
the workflow for the exact revision, staged common digest and outcome. Partial
rows still need broader qualification. The table does not certify conformance.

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

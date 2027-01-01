# Immich album sync

A headless Spring Boot worker for two or more Immich v2 accounts. Each poll takes the
union of private album names and their assets, in both directions. Run one
worker per group. Use only with accounts allowed to see all of each other's
private albums, including future ones.

## Run

Install JDK 21. Set the following variables in the worker's environment.
Supply keys through your secret manager. Use HTTPS outside a trusted network.

| Variable | Value |
| --- | --- |
| SYNC_INSTANCES_0_URL | First API base, e.g. https://photos.example.org/api |
| SYNC_INSTANCES_0_KEY | First account's API key |
| SYNC_INSTANCES_1_URL | Second API base including /api |
| SYNC_INSTANCES_1_KEY | Second account's API key |
| SYNC_INSTANCES_2_URL | Optional third API base including /api |
| SYNC_INSTANCES_2_KEY | Third account's API key if configured |
| SYNC_INTERVAL | Delay after each poll, default PT15M |
| SYNC_DRYRUN | Defaults to true. Set to false to allow additions |

Add more URL and key pairs with consecutive indexes starting at zero.
Every account contributes albums and receives all missing content from the group.
For example, if the first two accounts each have a different photo in Trip
and the third has no Trip album, all three end up with Trip and both photos.

Existing two-account deployments can keep SYNC_LEFT_URL, SYNC_LEFT_KEY,
SYNC_RIGHT_URL and SYNC_RIGHT_KEY. When switching to indexed settings,
remove all four legacy variables. Mixing the formats fails at startup.

All keys need album list/read/create and add-asset access, plus asset
duplicate check, original download and upload access. No delete access is needed.

```sh
./gradlew test bootJar
java -jar build/libs/immich-album-sync.jar
```

The first poll starts immediately. Check the logs for expected album names,
creation plans and missing membership counts. Dry runs only read albums.
They do not check transfer permissions or distinguish uploads from reuse.
Restart with SYNC_DRYRUN=false to sync. Protect logs as they contain album names.

## Behavior and limits

- Matches names exactly, including case. Skips a name if any account lists
  multiple matches or a shared or link-shared album. Avoid changing sharing
  settings during a poll. Empty albums are copied too.
- Compares Immich checksums, never cross-server IDs. Existing library assets
  are linked by destination ID. Missing originals are downloaded one at a time,
  verified against Immich's SHA-1 checksum and uploaded with their filename and
  timestamps. Reserve temporary disk space for the largest original.
- Never deletes, renames, overwrites, unshares or restores from trash.
  Removing a membership on one side can cause it to reappear. Renaming an
  album can produce two albums. A trashed duplicate can block an addition.
- Copies original files and memberships only. Edits, descriptions, sharing,
  ordering, stacks, and live photo relationships are outside the sync.
- The worker reads all catalogs before writing. If one is unavailable, the
  poll stops to avoid missing shared or ambiguous names. A failed album detail
  read skips that name across the group. A write failure on one destination
  allows other destinations to continue.
- Failures are logged and retried by recomputing differences on the next poll.
  An interrupted upload may leave an unalbumed asset until then.
- Targets the Immich v2 API with assets embedded in GET /albums/{id}
  (v2.5.6 and v2.7.5 schemas). Tests use local HTTP fixtures.

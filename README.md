# Immich album sync

A headless Spring Boot worker for two Immich v2 accounts. Each poll takes the
union of private album names and their assets, in both directions. Run one
worker per pair. Use only with accounts allowed to see all of each other's
private albums, including future ones.

## Run

Install JDK 21. Set the following variables in the worker's environment.
Supply keys through your secret manager. Use HTTPS outside a trusted network.

| Variable | Value |
| --- | --- |
| SYNC_LEFT_URL | First API base, e.g. https://photos.example.org/api |
| SYNC_LEFT_KEY | First account's API key |
| SYNC_RIGHT_URL | Second API base including /api |
| SYNC_RIGHT_KEY | Second account's API key |
| SYNC_INTERVAL | Delay after each poll, default PT15M |
| SYNC_DRYRUN | Defaults to true. Set to false to allow additions |

Both keys need album list/read/create and add-asset access, plus asset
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

- Matches names exactly, including case. Skips a name if either account lists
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
- Failures are logged and retried by recomputing differences on the next poll.
  An interrupted upload may leave an unalbumed asset until then.
- Targets the Immich v2 API with assets embedded in GET /albums/{id}
  (v2.5.6 and v2.7.5 schemas). Tests use local HTTP fixtures.

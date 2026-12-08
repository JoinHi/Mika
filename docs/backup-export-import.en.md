# Backup & data (Settings > Backup & data)

Export everything to a plain ZIP file, or restore from one. The ZIP is not encrypted
on purpose: it is a simple file the user hands to the new install.

## Why a backup is needed

Secrets are AES-GCM encrypted with AndroidKeyStore keys, and uninstall invalidates
those keys, so raw files cannot be carried to a differently signed install. Android
Auto Backup is off for this app, and the private data directory cannot be pulled
from a non-rooted phone. Export only works while the old install is still installed:
only it holds the KeyStore keys that can decrypt the data.

## What it does

`BackupEngine` walks the app's files directory and SharedPreferences, decrypts
every encrypted file with its own KeyStore key, and packs the plaintext into one
ZIP with a `manifest.json` (backup format version 1). Import validates the whole
ZIP first (manifest, version, entry list, paths), then re-encrypts every secret
under the fresh install's KeyStore keys.

## What is included

Everything in the app's files directory and SharedPreferences except the
directories listed below. That covers:

- Providers and model keys, chats, personas, skills, memory, workflows, saved
  checklists, task run records (without their screenshots), proactive data, schedules.
- Mini apps and their data (each mini app's database is written back to disk just
  before export).
- Linked channel accounts: WeChat, Telegram, Discord and Slack.
- Connection secrets: the token computers use to reach Mika's MCP server, the
  relay pairing, MCP server credentials, and network/container proxy settings.
- The device unlock credential (the PIN or password Mika uses to unlock the phone,
  if you set one) and project environment variables.
- Settings, including web search/fetch keys, voice/speech accounts, call history and
  settings, SMS login consent, device directory settings, and the app language.

All of these are written to the ZIP in plaintext.

## What is not included

- Directories deliberately left out because they are large or only make sense on
  this phone (`BackupEngine.excludedDirs`; import also leaves the new install's copy
  of them alone):
  - `sandbox`: the sandbox workspace;
  - `library-attachments`: file library attachments;
  - `voice-models`: offline voice packs (download them again after restoring);
  - `call-recordings`: call recordings;
  - `runs/*/screens`: screenshots saved with each task run (the run record itself is
    included);
  - `personal/replays`: replay frames of personal-mode conversations.
- Wireless-debugging pairing (kept outside the files directory; re-pair after import)
  and the accessibility service setting (turn it back on in Android Settings).
- Caches and WebView data (cookies, site storage): they live outside the files
  directory.

A provider key or an encrypted preference value that can no longer be decrypted is
left out (listed in the manifest as `skippedProviderKeys` / `skippedPrefs`) and the
export still completes; the screen says how many were skipped. Any other encrypted
file that cannot be decrypted fails the whole export.

## Limits

- **128 MB cap.** Export stops with an error once the data would exceed 128 MB, and
  import refuses a ZIP whose contents are larger than that (the whole backup is read
  into memory to validate it before anything is written).
- **Newer backups are refused.** A backup exported by a newer Mika than the one
  installed is not imported; the screen asks you to update Mika first. A backup with
  an unknown format version is refused too.
- **Replace all.** When the install already has chats or providers, import needs a
  Replace all confirmation; files that are not in the backup are removed (except the
  excluded directories above).

The ZIP contains all secrets in plaintext. The screen warns the user to keep it
private, not share it, and delete it after importing. Nothing is uploaded anywhere.

## After an import

Providers, chats and memory are loaded once at startup and cached in memory, so
the restored data only takes effect after a restart. The import dialog offers to
close the app; the user reopens it, re-pairs wireless debugging, and turns the
accessibility service back on.

## Code

- `app/src/main/java/com/wangzan101/mika/backup/BackupEngine.kt`: the ZIP
  engine, the excluded directories, the encrypted-file registry, the size cap and
  the manifest. Pure JVM, no Android APIs, so unit tests run it with a fake `KeyCipher`.
- `app/src/main/java/com/wangzan101/mika/backup/BackupPrefs.kt`: the
  SharedPreferences values that are stored as base64 ciphertext, and the XML
  transform that decrypts them on export and re-encrypts them on import.
- `app/src/main/java/com/wangzan101/mika/backup/ui/BackupScreen.kt`: the Settings
  screen (export via the system file picker, import with a Replace all
  confirmation when data already exists).
- `app/src/test/java/com/wangzan101/mika/backup/BackupEngineTest.kt`:
  round-trip with two different keys, corrupt ZIP, unknown future format
  version, and import over existing data.

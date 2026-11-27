# Desktop game selection and restore policy

## Selection

Manual selection accepts a readable local `.jar` at a safe path. The JAR is
never executed or loaded as code by selection or restore. PDSync retains a
content fingerprint to detect changes to the selected file, not to authenticate
its publisher.

Automatic discovery checks a bounded JAR/ZIP and its manifest for the Shattered
desktop launcher, game identity, release label, and positive integer build.
Missing or ambiguous metadata, malformed archives, and inspection limits can
prevent automatic identification, but users can still select the file manually.
There is no checksum, release, or release/build-pair allowlist. The legacy
`TargetGame.trusted` field means the metadata was identified, not that the JAR
was authenticated.

## Restore

The desktop app does not gate restores on the selected JAR's release or build,
or on the snapshot's save writer version. Older, newer, and unknown versions do
not prevent a restore. Version detection, where available, is informational.
The selected JAR path, snapshot content and game package, and existing overwrite
protections are still checked. This does not change Android restore policy.

Restore copies save bytes as-is. It does not make incompatible versions
compatible: the installed game may still refuse to open a restored save.

## Static evidence from supplied JARs

The supplied 3.3.8 and 4.0.3 desktop JARs declare builds 896 and 932 respectively.
Static disassembly showed their game previews rejecting writers below 802 and
850, respectively. Those are game-side checks, not PDSync restore limits.
The games were not launched, and no real saves were modified.

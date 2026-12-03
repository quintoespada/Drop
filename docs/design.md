# Drop UI

**No cables. No cloud. Just transfer.**

| Role | Color |
| --- | --- |
| Canvas | #101416 |
| Raised surface | #1B2224 |
| Text | #EEF6F2 |
| Secondary | #A2B2AB |
| Mint / ready | #73E6BD |
| Hairline | #30413A |
| Error | #FF9C91 |

Use restrained translucency and a fine border rather than live blur. Keep
interaction feedback subtle and support reduced motion. Accent presets are mint, cyan, lilac, amber and rose, saved per device and applied immediately. The graphite canvas remains independent of the selected accent; text contrast must stay readable. Primary actions and
ready-state indicators can use mint; prose and device names stay near-white.

## Desktop

Header: Drop, network state, settings. Main workspace: device list on the left;
large file drop area on the right. Direct click must also open a file picker.
Show the active transfer and only the most recent statuses beneath. Settings:
device name, destination, trusted devices, theme. Closing to the tray must retain
a clear command to quit and stop accepting new transfers.

## Android

Main screen: local network state, found devices, recent statuses. The system
Share sheet arrives on the target picker with the number of already selected
files; do not make the user pick them again. Show file, peer, byte count, speed,
ETA, progress, cancel. Settings remain separate. Receiving in the foreground
is the baseline; no promise of around-the-clock availability in v1.

## State copy

- No devices: «Открой Drop на другом устройстве в той же сети».
- Direct path: «Не видишь устройство? Ввести IP».
- Pairing: «Сравни весь код на обоих устройствах. Если он отличается, отклони подключение».
- Incoming: show approved peer, real file name and size before writing.
- Progress: use an indeterminate indicator if a total is not available yet.
- Error: distinguish declined, cancelled, connection lost and storage problem.

# QuickChat

Quick Share-style nearby file sharing + chat (Java, Material 3).
Engine: Google Nearby Connections API (same tech as Quick Share).

## Open / Build
1. Android Studio (Koala or newer, JDK 17) -> Open -> select this folder.
2. Let Gradle sync.
3. Run on TWO real Android phones (min Android 10 / API 29, Google Play Services required).

## What is new in 1.1
- Search fix: checks Bluetooth, Wi-Fi and Location, shows exactly which one is OFF (tap to open its
  settings), retries automatically, restarts when the radio is switched ON. Radar animation keeps running.
- One chat per phone: stable device id (survives reinstall) + old duplicate chats are merged.
- Chat screen in Google Messages style (grouped bubbles, day headers, image/video previews). No call button.
- Tap the name / folder icon on top of a chat: Shared files with All, Images, Videos, Audio, Links, APKs, Docs.
- Received files: Internal storage/QuickChat/<Images|Videos|Audio|Documents|APKs|Voice>
  (needs "All files access", asked once; otherwise Pictures/Movies/Music/Download -> QuickChat).
- Speed: point-to-point strategy (Wi-Fi Direct/hotspot upgrade), Wi-Fi + CPU locks, 1 MB copy buffer,
  throttled progress updates, cancel a transfer by tapping its bubble. Best speed is with one device at a time.
- No emojis anywhere, only icons.

## What is new in 1.2
- Connect screen redesigned like Quick Share: "You'll appear as" card + one "Turn on Bluetooth" button.
  Tap it -> system dialog switches Bluetooth on (no Settings screen), Location is switched on the same way
  (Google dialog), then the finding-devices animation + nearby devices appear inside the same card.
  Re-scan button sits in the top-right corner of that card.
  Wi-Fi / hotspot / Wi-Fi Direct are switched on by Nearby Connections (Play services) during transfer,
  same as Quick Share; Android does not let a normal app toggle them by itself.
- Chat looks like Google Messages: rounded chat sheet, "Saturday 20 Jun * 9:00 pm" separators,
  pill input with + / emoji / photos, big round mic-send button, input grows up to 5 rows.
- Long-press = selection mode (circles on the left, X + count + copy + delete + more on top).
- Swipe a message to the right (or select one -> more -> Reply) to reply; tap the quote to jump to the original.
- Preview of every image / video is saved privately. If the original file is deleted from the phone the preview
  stays, and tapping it shows "Image / Video / File not available".
- Images, videos and audio open inside the app (zoomable image viewer, Media3 video / audio player).

## What is new in 1.3
- Connection request = Quick Share style bottom sheet titled "QuickChat" ("From <phone>", PIN, Decline / Accept).
  Works even when the app is only in recent apps or the screen is locked: a heads-up notification (with
  Accept / Decline buttons) is posted, and if "Display over other apps" is allowed (asked once) the sheet opens by itself.
- Attach (+) and gallery no longer send at once: chosen files wait in a tray above the message box, you can add a
  message, remove files with the small X, then press Send (message + files go together).
- Gallery icon opens the system photo picker (bottom sheet, Google Photos when installed).
- Replying (swipe) works together with files: reply + file + message in one send.
- New bin icon (outlined, Google Messages style).
- Files (documents, zip, apk, audio) are shown as a distinct card: coloured icon with the extension (PDF, ZIP, DOCX...),
  bold name, size. Pictures / videos keep their big preview.
- Reply preview: shows the picture / video thumbnail (or coloured file icon) and up to 4 lines of text; swiped bubble is no
  longer clipped; the quote inside a bubble also shows 4 lines.
- New curved reply arrow in a round themed button while swiping.

## What is new in 1.4
- Chats tab, long press = Google Messages style selection: round tick on the avatar + rounded row highlight (animated),
  selection bar in the same colour as the status bar (no different strip behind it), bar slides / fades in.
  Buttons: Pin / Unpin (hidden when the selection is mixed), Rename (only when ONE chat is selected), Delete, 3-dot menu
  (Select all / Deselect all). Pinned chats stay on top and show a pin icon. Back button leaves selection mode.
  (Database version 4: new `pinned` column, old chats are kept.)
- Connection request sheet: smoother slide-up (scrim fades in), slides down on Accept / Decline, and a short
  Quick Share style chime (res/raw/request_chime.wav) plays when it pops up. Background case: the notification
  channel "Connection requests" carries the same chime.
- Speed: (1) while a big file (>2 MB) is moving, scanning + advertising are paused so the Wi-Fi / hotspot link gets
  the whole radio, they resume 2 s after the transfer; (2) with "All files access" a received file is MOVED into
  QuickChat/<folder> instead of copied again (instant, no second wait after 100%); (3) 2 MB copy buffer fallback.

### 1.4.1
- Status bar: the Connect tab used to repaint it white and that stayed on the Chats tab. Now Connect, Chats and the
  chat screen always use the same tone as their top bar.
- Selection icons: outlined Google Messages style (pin, unpin, rename pencil, bin, 3-dot, X).
- Selection tick: soft fade + tiny grow (88% -> 100%), no bounce, nothing above 100% so it is never clipped.
- File bubble redesigned: one clean row inside the bubble (no double frame), rounded coloured tile, name, info line.
  While moving: progress ring with X on the tile (tap = cancel), thin bar, "x MB of y GB - 12 MB/s".
  Failed: red "Failed" info line and a faded tile.
- Connection chime: new soft two-note sound, about 5x quieter, slow attack, low-passed (no harsh / noisy top end).

## What is new in 1.5
- Delivery / read ticks: tap one of YOUR sent messages and a tick slides open under it (the bubbles glide up smoothly).
  Outlined single circle = sent, outlined double circle = delivered, filled double circle = read (the other phone
  opened the chat). Database version 5 (new `receipt` column, old chats are kept).
- Connection stability: the "is the other phone still there" check is patient now (a Wi-Fi Direct / hotspot upgrade can
  pause traffic for seconds and used to drop a good link); foreground service start / stop is debounced and can no
  longer crash the app ("did not call startForeground"); a bad message or a failed background job is logged instead of
  crashing; a connection nobody owns is closed.
- Scanning: scan restarts are 3x rarer (Android throttles frequent BLE scan restarts and results silently stop), failed
  restarts recover by themselves, advertising + search retry with growing pauses, long / non-English device names are cut
  to the size Nearby accepts, and nothing starts scanning while a phone is connected (the fast link keeps the radio).
- Chat: a new message scrolls smoothly when you are at the bottom, and does not pull you away while reading old ones.

## Connect tab - smooth list, Connected / Others, disabled QR buttons
- Found phones now appear smoothly: rows are keyed by device id (not the Nearby endpoint id), the shown name (including a
  rename from the Chats tab) is decided before the row is drawn, rows fade in / out / glide (no `notifyDataSetChanged`,
  no change cross-fade), the list keeps first-seen order (a restarted search no longer shuffles rows), the radar keeps a
  fixed size (no jump when the first phone shows up), the status line cross-fades, and the nested `animateLayoutChanges`
  that fought with the RecyclerView is gone (only the outer one that expands the card is kept).
- After connecting, coming back from the chat to the Connect tab shows the connected phone under **Connected** and the
  search stays stopped (the fast link keeps the radio). **Re-scan** now really searches again while connected
  (`NearbyManager.rescan()` -> `forceScan`); found phones are listed under **Others**.
- "Show my QR" / "Scan QR" buttons are dimmed and disabled until Bluetooth, location and permissions are on, and light
  up by themselves when they are.

## Font
Google Sans Flex (ROND=100 "Rounded" instances, Regular/Medium/Bold) is bundled in `res/font/` (SIL OFL 1.1).
Message text and the message input keep the normal system font.

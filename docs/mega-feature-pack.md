# RE feature pack A-AD (2026-12-18)

Patch: `NewX: RE feature pack A-AD` (default off at patch selection; select it
together with Swiss profile + Disconnect Google for the full Swiss setup).
Every feature has its own Advanced Piko toggle. Privacy Q/R/A default ON,
risky features default OFF. Flag-preset features apply at app start and need
an app restart after toggling. Manifest parts (queries strip, permission
diet, payments/KYC components off, icon aliases) apply at patch time.

Status per letter (compile + patch-apply proven on X 12.51; phone test is
still the gate for every runtime behaviour):
A anti-tracking, B hide seen (local store), C PiP/audio-only flags,
D quality/4K flags, E undo delay helper, F DM ghost interceptor,
G debug flags (internal endpoints stay off), H copy text helper,
I hide metrics helper, J Grok auto-translate flags, K Grok Imagine flags
(quota server-checked), L Spaces flags, M XChat extras flags,
N big-picture flags (needs push), O sports flags (region may gate),
P group media capture + sealed manifest export + VM harvester
  (spikes unproven: ton blob access without session, real chunk size;
   ckey capture hook not built, ckeyVersions empty),
Q Swiss privacy total, R WebView cage, S kill-switch/leak log/split-tunnel,
T multi-account profile vault (no cookies/passwords; ToS warning),
U bulk download/export of captured media, V vault + EXIF scrubber,
W text-only saver, X scheduler/thread splitter (local queue only),
Y regex filter (local only, no mass server actions),
Z local analytics indication, AA flag presets, AB icon/voice components,
AC encrypted local backup, AD permission diet/payments off.

Server-gated and not opened: X Money/KYC, Premium/edit/long post,
calling booking, Grok quota, age/region gates, DM content of non-members.

Batch E candidates (Advanced orders 870-891, all default OFF, live toggles):
ghost compose (local scheduled drafts + alarm notification, manual send via
prefilled composer — no unattended posting), composer templates with
variables + offline thread queue, timeline dedupe (per-pass id/content
hash), advanced filter (scored regex rules + expiry word/account mutes;
the Y regex filter is now wired into the timeline filter), captured-media
download grouped by source operation (thread/profile) with manifest,
OCR + translate (on-device OCR, online translator provider — no offline
translate model is bundled in X), batch face blur (framework FaceDetector,
frontal faces, confirm-before-save) + EXIF strip, one-hand in-app floating
button (no overlay permission), full local backup (all catalog settings +
post-filter rules + mega prefs, PBKDF2/AES-GCM, no cookies/tokens/captures),
and local stats (unique posts seen, scroll-time estimate, session quota
from Content-Length headers).

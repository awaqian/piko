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

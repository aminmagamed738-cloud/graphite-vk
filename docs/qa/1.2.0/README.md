# QA: 1.2.0 candidate

Implemented: distinct subscriber/admin paths; subscriber initial/refresh TURN delegation; server-owned session; explicit admin consent; pinned HTTPS; no local-VK/anonymous-VK/direct-VPN fallback for subscribers.

Automated checks: Python broker/gateway unit tests use fake VK/native responses; they do not constitute a real VK login. Android JVM test totals, build metadata and original signing certificate are recorded in tooling/release120.json after final build. APK-embedded Python/installer sources must match this source tree.

Production control-plane check (2026-12-04): `/admin/info` advertises server-vk-v1; unauthenticated admin denied; saved VK session absent; 19 native access records preserved; WDTT start timestamp remains 2026-12-02 12:02:34 UTC; native access database, management token/certificate/key unchanged. Only graphite-control restarted. No cookie/account token copied out.

Android emulator role screenshots/checks, if present in this directory, cover clean install, user home/settings, explicit administrator setup and no automatic wizard reopening. They do NOT cover real VK, working VPN traffic, physical-device throughput or fresh VPS installation.

Known release blockers for stable: first actual admin VK login and real-device VPN/refresh; pure-Go fresh-server broker support; VK-side owned-call cleanup/renewal; control-plane reachability under restrictive whitelists. See release notes. Keep prerelease=true and latest=false.

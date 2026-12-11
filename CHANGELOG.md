# Changelog

## [0.2.0](https://github.com/enemyrpg/fireside-plugin/compare/v0.1.0...v0.2.0) (2026-12-11)


### ⚠ BREAKING CHANGES

* the plugin needs a server with contract 1.44.0 or newer (Fireside server 0.4.0); against an older server the queue is held until the server is updated.

### Features

* icon upload off by default and https for remote servers ([#21](https://github.com/enemyrpg/fireside-plugin/issues/21)) ([1d88e1f](https://github.com/enemyrpg/fireside-plugin/commit/1d88e1fb6b9c7e33489e52f9bfb05e23373771aa))
* send the bank at logout and at most hourly on world hop ([#20](https://github.com/enemyrpg/fireside-plugin/issues/20)) ([6cba609](https://github.com/enemyrpg/fireside-plugin/commit/6cba609081f8a73694043db586fc3296dc8002ff))
* session summary instead of heartbeats ([99d553e](https://github.com/enemyrpg/fireside-plugin/commit/99d553eb1958f9bf3304b0c670610f6a87d9d5ea))
* sync at login, logout, on Sync now and at most every hour ([#18](https://github.com/enemyrpg/fireside-plugin/issues/18)) ([68b4f0f](https://github.com/enemyrpg/fireside-plugin/commit/68b4f0fe302ac85a6ff746143d53390f3e81eff7))


### Bug Fixes

* separate event queue per client ([#19](https://github.com/enemyrpg/fireside-plugin/issues/19)) ([c2bea9f](https://github.com/enemyrpg/fireside-plugin/commit/c2bea9f57e70a9d126e634f03f07c506fa1c718f))

## 0.1.0 (2026-11-22)


### Features

* bank contents, potion storage, inventory and equipment ([691de82](https://github.com/enemyrpg/fireside-plugin/commit/691de82aa11d0cf444316f80ea10baffcc1b87af))
* item, skill and boss icons for the dashboard ([691de82](https://github.com/enemyrpg/fireside-plugin/commit/691de82aa11d0cf444316f80ea10baffcc1b87af))
* loot, kill counts and personal bests ([691de82](https://github.com/enemyrpg/fireside-plugin/commit/691de82aa11d0cf444316f80ea10baffcc1b87af))
* on-disk queue that sends events to your own Fireside server ([691de82](https://github.com/enemyrpg/fireside-plugin/commit/691de82aa11d0cf444316f80ea10baffcc1b87af))
* personal best records from the TFA records table ([691de82](https://github.com/enemyrpg/fireside-plugin/commit/691de82aa11d0cf444316f80ea10baffcc1b87af))
* pets ([691de82](https://github.com/enemyrpg/fireside-plugin/commit/691de82aa11d0cf444316f80ea10baffcc1b87af))
* quests and achievement diaries ([691de82](https://github.com/enemyrpg/fireside-plugin/commit/691de82aa11d0cf444316f80ea10baffcc1b87af))
* raids with purples and team size ([691de82](https://github.com/enemyrpg/fireside-plugin/commit/691de82aa11d0cf444316f80ea10baffcc1b87af))
* sessions, screen time and AFK time ([691de82](https://github.com/enemyrpg/fireside-plugin/commit/691de82aa11d0cf444316f80ea10baffcc1b87af))
* side panel with a toggle per data type, connection status and a clock check ([691de82](https://github.com/enemyrpg/fireside-plugin/commit/691de82aa11d0cf444316f80ea10baffcc1b87af))
* XP gains per skill ([691de82](https://github.com/enemyrpg/fireside-plugin/commit/691de82aa11d0cf444316f80ea10baffcc1b87af))


### Bug Fixes

* use port 3100 in the server URL example ([#8](https://github.com/enemyrpg/fireside-plugin/issues/8)) ([47fbd5f](https://github.com/enemyrpg/fireside-plugin/commit/47fbd5f0049d60402a85c3da9943d8bce93d2a09))

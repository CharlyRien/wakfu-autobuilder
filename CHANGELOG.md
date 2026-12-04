# Changelog

## [1.20.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.19.0...wakfu-autobuilder-1.20.0) (2026-12-04)


### Features

* game data updated to Wakfu 1.94 ([#293](https://github.com/CharlyRien/wakfu-autobuilder/issues/293)) ([9da3e3e](https://github.com/CharlyRien/wakfu-autobuilder/commit/9da3e3e520dbb084f1ef7f23db709aebdab39393))

## [1.19.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.18.1...wakfu-autobuilder-1.19.0) (2026-11-20)


### Features

* impose skill points before the search, leave useless points unplaced ([#290](https://github.com/CharlyRien/wakfu-autobuilder/issues/290)) ([4e0b872](https://github.com/CharlyRien/wakfu-autobuilder/commit/4e0b872fd08d435faecbab63991649a5f9e927d0))


### Bug Fixes

* **data:** HP-gated sublimations give nothing in the berserk scenario ([#288](https://github.com/CharlyRien/wakfu-autobuilder/issues/288)) ([711cb1a](https://github.com/CharlyRien/wakfu-autobuilder/commit/711cb1aae5d3e528aece8b45508f820d96a50247))
* **solver:** a conversion lands before a start-of-turn condition is tested ([#286](https://github.com/CharlyRien/wakfu-autobuilder/issues/286)) ([a716400](https://github.com/CharlyRien/wakfu-autobuilder/commit/a716400e8e38b1c313873c4dea86d2d8f4c63735))


### Performance Improvements

* **solver:** dead-label filter in the max-damage certificate, measured subsolver portfolios ([#289](https://github.com/CharlyRien/wakfu-autobuilder/issues/289)) ([7bc1f44](https://github.com/CharlyRien/wakfu-autobuilder/commit/7bc1f44e7a2081a4c7d82f3cd689ac6fb665c361))

## [1.18.1](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.18.0...wakfu-autobuilder-1.18.1) (2026-10-14)


### Performance Improvements

* **solver:** literal rune pick classes on every max-damage fold, and LNS-first small hard legs ([#276](https://github.com/CharlyRien/wakfu-autobuilder/issues/276)) ([bc005ef](https://github.com/CharlyRien/wakfu-autobuilder/commit/bc005efdba87a2e0b6933ca211282c34466d6a32))

## [1.18.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.17.0...wakfu-autobuilder-1.18.0) (2026-10-13)


### Features

* sublimations stack to their level cap, and forced sublimations take a level ([#269](https://github.com/CharlyRien/wakfu-autobuilder/issues/269)) ([6f0c6d2](https://github.com/CharlyRien/wakfu-autobuilder/commit/6f0c6d2bba7098804a174dfffbc71935132cfc80))


### Bug Fixes

* **solver:** exact mixed max-damage runes, faster than v61, and level-245 badges again ([#275](https://github.com/CharlyRien/wakfu-autobuilder/issues/275)) ([1c0c6d2](https://github.com/CharlyRien/wakfu-autobuilder/commit/1c0c6d24ac55e3a41fbc683f472f17cac81bd183))

## [1.17.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.16.0...wakfu-autobuilder-1.17.0) (2026-10-08)


### Features

* **gui:** a Settings screen for processor use, the optimality proof, the interface and the app version ([bfe8d5c](https://github.com/CharlyRien/wakfu-autobuilder/commit/bfe8d5cb1b141af2df3147ff1648eddbe173f8e3))
* **gui:** pickers show what you chose, and the boss picker scrolls to your current boss ([#260](https://github.com/CharlyRien/wakfu-autobuilder/issues/260)) ([d9f69a0](https://github.com/CharlyRien/wakfu-autobuilder/commit/d9f69a0c1eac18b2338e485fa838b1f7f2778f78))
* one CPU budget caps the threads of the search and the proofs ([72bf150](https://github.com/CharlyRien/wakfu-autobuilder/commit/72bf150399e357ffed52ae335131afc4aaf605ad))


### Bug Fixes

* **gui:** combat sublimations say their effect is not counted by the search ([c5352f2](https://github.com/CharlyRien/wakfu-autobuilder/commit/c5352f29ef991aa147cbec831a86eea2e457e43a))
* **gui:** show level-scaled Light spell damage ([9a668f2](https://github.com/CharlyRien/wakfu-autobuilder/commit/9a668f258d89e4092b26b7006e38235042cfe965))
* **spells:** use client costs ranges and localized names ([77f9a39](https://github.com/CharlyRien/wakfu-autobuilder/commit/77f9a393053796bbd37c85ca2d920dd6699718e0))


### Performance Improvements

* domination ignores stat gates that can never fail and gates of dominated items ([b2295ec](https://github.com/CharlyRien/wakfu-autobuilder/commit/b2295eca3b8db439f927a34483c6ce60508fc4a0))

## [1.16.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.15.0...wakfu-autobuilder-1.16.0) (2026-10-07)


### Features

* **data:** boss portraits come from Ankama's static host ([14366e5](https://github.com/CharlyRien/wakfu-autobuilder/commit/14366e505c3cf3addebebe97a716627020acaeaf))
* **data:** spell and passive names come from the game client in every language ([2927824](https://github.com/CharlyRien/wakfu-autobuilder/commit/292782430daaab458805de9fda780888af08b337))
* **gui:** the app is available in Spanish and Portuguese ([#257](https://github.com/CharlyRien/wakfu-autobuilder/issues/257)) ([751d1b7](https://github.com/CharlyRien/wakfu-autobuilder/commit/751d1b7cdf10fb8421b50f290bb2843f095d695a))

## [1.15.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.14.2...wakfu-autobuilder-1.15.0) (2026-10-07)


### Features

* badge saved builds a new search may improve as obsolete ([#245](https://github.com/CharlyRien/wakfu-autobuilder/issues/245)) ([f7ec4e1](https://github.com/CharlyRien/wakfu-autobuilder/commit/f7ec4e1bf715dc0d360365e1cba58a944d529b82))
* bdata-extractor decodes the items' equip conditions into item-criteria.json ([3ae62c2](https://github.com/CharlyRien/wakfu-autobuilder/commit/3ae62c222628174e2971fa1691639dc7c83786e5))
* equip conditions name the achievement they need ([ed38251](https://github.com/CharlyRien/wakfu-autobuilder/commit/ed3825183f72cfbeef007536fb8f402d72d9e46e))
* **gui:** show each item's equip conditions in the picker and the item tooltips ([29d052f](https://github.com/CharlyRien/wakfu-autobuilder/commit/29d052f68069f6bd133450f4b4d285150c5ade4f))
* remember the request being edited between launches ([350eff0](https://github.com/CharlyRien/wakfu-autobuilder/commit/350eff08862b8b1707b3b5b080dc2a9e15743f85))


### Bug Fixes

* "Stop at 100% match" stops a precision search at its first 100 % build ([f55bc98](https://github.com/CharlyRien/wakfu-autobuilder/commit/f55bc987486ddf81ec4320e2aef17c14ab365e47))
* a blank target asks for nothing, and a reloaded build keeps no proof made on the old pre-filtered pool ([89a457c](https://github.com/CharlyRien/wakfu-autobuilder/commit/89a457c1737a7eba44ea8f2ddd1bfb2f5af0492d))
* a floor counts the random rolls a player can put on it, and every max-damage reader sees what the solver sees ([214fddc](https://github.com/CharlyRien/wakfu-autobuilder/commit/214fddc2efbafa461354cb03fd879178c7133960))
* a most-masteries leg with floors starts its floored stage from the warm start when the relaxed one found nothing ([42651c6](https://github.com/CharlyRien/wakfu-autobuilder/commit/42651c6d550c25b7e53aafd4efa50378114a4f41))
* a negative random resistance lands where the game lets you put it, with or without a floor ([89bd0f4](https://github.com/CharlyRien/wakfu-autobuilder/commit/89bd0f480e329c2f738e5f47a81b0f1ae28036d5))
* a reloaded build keeps no proof its older search could not make, blank fields included ([60d5a08](https://github.com/CharlyRien/wakfu-autobuilder/commit/60d5a08718ff3b4e8eec3d039cdf53b59ac708f0))
* a target of 0 means never negative in every mode, and no longer adds an element to the request ([b445e9a](https://github.com/CharlyRien/wakfu-autobuilder/commit/b445e9acafeaaf9a63ffeb92ac9ac344f43dfbf3))
* builds respect the items' equip conditions — nation swords need their ring, class items go to their class, excluding rings are never combined ([0d20246](https://github.com/CharlyRien/wakfu-autobuilder/commit/0d20246f1529959dfdab4bd5b33b3c3df00ce315))
* **cli:** negative stat targets are rejected with a clear message instead of an empty search ([7b9d620](https://github.com/CharlyRien/wakfu-autobuilder/commit/7b9d620af347ea3f1737393efb8a6feba58211f1))
* **cli:** the precision match never reads above 100% ([938bd65](https://github.com/CharlyRien/wakfu-autobuilder/commit/938bd65474279fca98ac1a59160e099786339095))
* forcing a ring or a nation sword no longer empties the second ring slot ([80515d6](https://github.com/CharlyRien/wakfu-autobuilder/commit/80515d67d42e93a527cadb0a1f13495a3a00f50f))
* **gui:** "Save as new" suggests a free name and never duplicates an existing build’s name ([2e482cb](https://github.com/CharlyRien/wakfu-autobuilder/commit/2e482cb00affeb0d96b98daeba0d6ea3b04b1ff8))
* **gui:** a max-damage result without a mastery request no longer shows "Requested mastery 0" ([c09d9b4](https://github.com/CharlyRien/wakfu-autobuilder/commit/c09d9b46dc4a874cc547ac13e264cd5bf0407129))
* **gui:** a passive's name is never cut in a narrow stats column ([3386dad](https://github.com/CharlyRien/wakfu-autobuilder/commit/3386dad94c83fb2377fcbd8811bc364afe541bfa))
* **gui:** a saved build that breaks an equip condition loses its proven-optimal flag on load ([1b2dc65](https://github.com/CharlyRien/wakfu-autobuilder/commit/1b2dc650f81a5ceeea794183720c03e73651a064))
* **gui:** a stopped Max Damage search keeps its per-position damage breakdown ([a77055b](https://github.com/CharlyRien/wakfu-autobuilder/commit/a77055b2c1069e7f7019c0b4b31de0e3a30d78b5))
* **gui:** an older-engine proof looks the same on a card and after a reload, and the library waits for the search to end before re-scoring ([5a80a00](https://github.com/CharlyRien/wakfu-autobuilder/commit/5a80a003b209be11f0e1d8d34c38e39b6a846159))
* **gui:** save, import and duplicate errors are explained in the player's language ([3c730ec](https://github.com/CharlyRien/wakfu-autobuilder/commit/3c730ec362038b121e36dac5db57fceebbf1d5f9))
* **gui:** stat icon fallbacks follow the player's language ([f505756](https://github.com/CharlyRien/wakfu-autobuilder/commit/f505756288486b73fdcaf6da0a79bc50256a8afa))
* **gui:** the empty-slot explanation shows after a finished search ([a5adfe4](https://github.com/CharlyRien/wakfu-autobuilder/commit/a5adfe40197650409b67bc3bc32d7f6e18709e92))
* **gui:** the last English-only labels are translated ([08523df](https://github.com/CharlyRien/wakfu-autobuilder/commit/08523df38de10abf51dbaedfaa03eba647f75b15))
* **gui:** viewing a build as damage shows its expected damage in the headline ([b20a049](https://github.com/CharlyRien/wakfu-autobuilder/commit/b20a049160e554f11d003716f243ae45f4501efa))
* **gui:** widened stats reflow into two columns without truncating labels or values ([66b23b6](https://github.com/CharlyRien/wakfu-autobuilder/commit/66b23b6b97baa7a53daa624eb22effbea801bf12))
* items with a stat condition are only worn when the build's out-of-combat sheet meets it ([#255](https://github.com/CharlyRien/wakfu-autobuilder/issues/255)) ([09ce499](https://github.com/CharlyRien/wakfu-autobuilder/commit/09ce499fcda483bb164beb6aba205ef9d6485aa2))
* relax-then-check reads the relaxed value twice, verifies the checked build, and checks an unproven relaxed incumbent too ([3694d01](https://github.com/CharlyRien/wakfu-autobuilder/commit/3694d01af783bf942e2fa296b2d07ae03efe8f4f))
* saved builds made before the item equip conditions read as obsolete (ENGINE_RESULTS_VERSION 2) ([1845e36](https://github.com/CharlyRien/wakfu-autobuilder/commit/1845e36332aa6782b4e895c71deb2f85abc60753))
* the epic budget follows the game's exclusivity groups, and the optimality check prices excluding rings exactly ([8162154](https://github.com/CharlyRien/wakfu-autobuilder/commit/81621547c82200fbaefa35c8e94e172dd5881214))
* the item picker lists every matching item, with a count and a slot filter ([4eb493a](https://github.com/CharlyRien/wakfu-autobuilder/commit/4eb493afaa8c4f6282134cab0ce18ff0f3fa0de7))


### Performance Improvements

* a floor that binds no longer slows the most-masteries proof down: the relaxed optimum is checked, not used as a cut ([53f8a72](https://github.com/CharlyRien/wakfu-autobuilder/commit/53f8a72822c3750e55a6e927aff4cd57715cc798))
* most-masteries proves a request with floors as fast as one without, by relaxing them first ([15f134f](https://github.com/CharlyRien/wakfu-autobuilder/commit/15f134f6b3475b5ea39e3d805b0190c7293a7297))

## [1.14.2](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.14.1...wakfu-autobuilder-1.14.2) (2026-10-05)


### Bug Fixes

* a precision row of target 0 keeps the random roll that stops the score halving ([cabbe55](https://github.com/CharlyRien/wakfu-autobuilder/commit/cabbe555625c1974b23e7fb2e88697772dfb842c))
* a saved build of a request on several elements of one family no longer restores a proof ([b818f55](https://github.com/CharlyRien/wakfu-autobuilder/commit/b818f5513f15a56f5bcff49dabb21dd34e0eacb2))
* precision halves the score once, like the solver, however many rows of target 0 are below 0 ([1a72266](https://github.com/CharlyRien/wakfu-autobuilder/commit/1a7226617561481da2239ce107603e719586124b))
* say why a request on several elements gets no optimality badge ([546bb55](https://github.com/CharlyRien/wakfu-autobuilder/commit/546bb553ade0e07993a33fdd89ce12debec8ece9))
* targets on several elements count each random-element roll once ([ee8559d](https://github.com/CharlyRien/wakfu-autobuilder/commit/ee8559dc648f25645374b7ccd79a9d9103b7bb7f))
* the multi-element item pre-selection keeps well-rounded items ([2761399](https://github.com/CharlyRien/wakfu-autobuilder/commit/276139960785bb173af93270d4e494adcf793f6d))
* the scorer keeps random-element rolls once the targets are met ([0e6ed86](https://github.com/CharlyRien/wakfu-autobuilder/commit/0e6ed86815c4e8f567956bdfd066a86c393b4155))


### Performance Improvements

* a build's per-element-row placement is searched once, not on every read ([3ae3f5a](https://github.com/CharlyRien/wakfu-autobuilder/commit/3ae3f5a517c6921fb4a229e06e9ee2b0108063ed))

## [1.14.1](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.14.0...wakfu-autobuilder-1.14.1) (2026-10-04)


### Bug Fixes

* a build loaded from My Builds is re-scored with the current rules ([2f4ce1a](https://github.com/CharlyRien/wakfu-autobuilder/commit/2f4ce1a8acae64e724fd50bcd512bfe8d50e0904))
* a reloaded build keeps its proof flag when nothing moved, and shows no stale search hint ([8284ec0](https://github.com/CharlyRien/wakfu-autobuilder/commit/8284ec080b26ffd955a8a27f4da96664903db61f))
* Neutralité, Ambition and Inflexibilité now require each secondary mastery to be zero or below ([e075135](https://github.com/CharlyRien/wakfu-autobuilder/commit/e0751351fde2f5065977ee147eab0d20a4fcf448))

## [1.14.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.13.0...wakfu-autobuilder-1.14.0) (2026-10-04)


### Features

* tighter "proven within X%" badge for Max Damage searches with targets ([379830d](https://github.com/CharlyRien/wakfu-autobuilder/commit/379830dade40e4541fdf053b7fa9c64d26ccc52e))


### Bug Fixes

* keep elemental runes out of secondary mastery caps ([8df8786](https://github.com/CharlyRien/wakfu-autobuilder/commit/8df8786432ddd4cd66e48e3977ef0538ee1f841a))
* the Dofus Pourpre counts its Elemental Mastery equal to your level ([cc4b48e](https://github.com/CharlyRien/wakfu-autobuilder/commit/cc4b48e2efc0ad0a696124e0c1feda23f01091a4))
* the domination pre-filter no longer evicts an item the optimum needs ([7e0f51f](https://github.com/CharlyRien/wakfu-autobuilder/commit/7e0f51f826a7a1860dea4e25b03057c0065c8b18))
* withhold optimality proofs for prefiltered requests ([d4f69bb](https://github.com/CharlyRien/wakfu-autobuilder/commit/d4f69bbb4e7163377be0796baa4e26b9a57c32a8))


### Performance Improvements

* max-damage rune choices keep only what a sublimation cap can need ([f81b8b4](https://github.com/CharlyRien/wakfu-autobuilder/commit/f81b8b414468715b21881c05ef25bb5c9ffdbae4))

## [1.13.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.12.0...wakfu-autobuilder-1.13.0) (2026-10-03)


### Features

* What's new shows player-facing release notes in the app language ([d3da862](https://github.com/CharlyRien/wakfu-autobuilder/commit/d3da86280d77d58d47e980fbf679a73d9b17c5dc))


### Bug Fixes

* a build saved with other game data now says so on its card and when loaded ([3aeaa69](https://github.com/CharlyRien/wakfu-autobuilder/commit/3aeaa69b6abe2215c9707b36e39df3ac7057798a))
* boss names follow the app language, and the boss list loses its garbled entry ([433fa61](https://github.com/CharlyRien/wakfu-autobuilder/commit/433fa6186e4b93172222a0bc739b313fc989970a))
* Max Damage builds show their damage and boss in My Builds and Compare ([b1c31a1](https://github.com/CharlyRien/wakfu-autobuilder/commit/b1c31a12930ab5f2ab40dc44074b3878791f29e6))
* no "0" headline before a search, and no empty "Desired vs Achieved" card ([669fbc4](https://github.com/CharlyRien/wakfu-autobuilder/commit/669fbc4b46d8a4c180f407a29f9d21896396df4d))
* request panel text no longer cut off, easier-to-read small text, clearer optimum badge ([65d6527](https://github.com/CharlyRien/wakfu-autobuilder/commit/65d6527c6a77d67b60f9545dceb4dd0f8bc8d37b))
* stopping a search keeps the build usable ([779152d](https://github.com/CharlyRien/wakfu-autobuilder/commit/779152d91f277bd0989482f6eaa7de6f4b0bba8f))
* switching the search mode keeps each mode's targets and results ([4a26ec8](https://github.com/CharlyRien/wakfu-autobuilder/commit/4a26ec8721cc221980dfcebdb6c24737f403ffc5))
* the Precision match never reads above 100% ([007ddae](https://github.com/CharlyRien/wakfu-autobuilder/commit/007ddae47fcb7db0b58120b813ab35795c841388))
* the Save dialog opens on the name field, closes with Esc and saves with Enter ([2867545](https://github.com/CharlyRien/wakfu-autobuilder/commit/286754562d6daefb9ae17dce70da1ff78e7e8c97))
* Zenith links are made once per build, and Zenith errors are readable ([4ae86c2](https://github.com/CharlyRien/wakfu-autobuilder/commit/4ae86c24074572cc81734bdd8eaad772505abb70))

## [1.12.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.11.0...wakfu-autobuilder-1.12.0) (2026-10-03)


### Features

* Max Damage: a search that keeps the default mastery row can now be upgraded to the proven best build ([644f3ef](https://github.com/CharlyRien/wakfu-autobuilder/commit/644f3ef6c31699c730d976dce769361f3bd03029))
* Max Damage searches with the default targets now get a "proven within X%" badge ([9eecbf7](https://github.com/CharlyRien/wakfu-autobuilder/commit/9eecbf73d0cabc8950a383d34fbb943f55f20147))
* Most Masteries searches with a Range target or targets set to 0 now get a "proven within X%" badge ([aa38b70](https://github.com/CharlyRien/wakfu-autobuilder/commit/aa38b70dac1b22b691966114aec326a3ee6c1751))
* The optimality check that keeps running after a search now explains itself, and can be stopped or turned off ([a7d6a4a](https://github.com/CharlyRien/wakfu-autobuilder/commit/a7d6a4a542a2a2a259d2c3631f80cf8fdfdabb3e))
* The Most Masteries "proven within X%" badge is ready as soon as the search ends ([d22d923](https://github.com/CharlyRien/wakfu-autobuilder/commit/d22d923900df75bade34dbc7ecdcb7cdea8e7658))
* Tighter "proven within X%" badges in Most Masteries ([332b201](https://github.com/CharlyRien/wakfu-autobuilder/commit/332b201660f6cf6686fe6090136708882bc83e78))


### Bug Fixes

* **cli:** --wp sets the Wakfu-point target instead of movement points ([3f4a85e](https://github.com/CharlyRien/wakfu-autobuilder/commit/3f4a85e715c3384878960c5e93037e2b74110752))
* Badges no longer claim a build is closer to the best than it is when items with negative critical hit are involved ([ec86d46](https://github.com/CharlyRien/wakfu-autobuilder/commit/ec86d4624d27a2c9a8f49a93c51b784fa5749dec))
* Requests with targets far out of reach no longer return an empty build ([c367d1c](https://github.com/CharlyRien/wakfu-autobuilder/commit/c367d1c463b3cfa14d6f881c991e3340b21fc272))
* Max Damage: the "proven optimal" badge could be wrong when the Featherweight sublimation was available (the Major "Movement Point and damage" skill was left out of the proof) ([a8528ec](https://github.com/CharlyRien/wakfu-autobuilder/commit/a8528ec70711319adc58b281f3f366a68e000624))


### Performance Improvements

* The Most Masteries "proven within X%" badge is computed about 7x faster ([e6571bc](https://github.com/CharlyRien/wakfu-autobuilder/commit/e6571bc4e56941d7dbcc2c50e94774560066fe9e))

## [1.11.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.10.0...wakfu-autobuilder-1.11.0) (2026-10-02)


### Features

* builds carry a "proven within X%" quality badge, refined silently in the background ([22dbcee](https://github.com/CharlyRien/wakfu-autobuilder/commit/22dbceea47ec9c54432baa15775bb81b40348d9a))
* game data updated to Wakfu 1.93 (Pourpre set, new lucky charms, Ignemikhal) ([55a1e6a](https://github.com/CharlyRien/wakfu-autobuilder/commit/55a1e6a272c717cbd54f39a59d2c9796b410191a))
* max-damage builds can now be proven optimal above level 140, with live proof progress ([22dbcee](https://github.com/CharlyRien/wakfu-autobuilder/commit/22dbceea47ec9c54432baa15775bb81b40348d9a))
* sublimations show their stacking level (e.g. 3/6) wherever they appear ([22dbcee](https://github.com/CharlyRien/wakfu-autobuilder/commit/22dbceea47ec9c54432baa15775bb81b40348d9a))


### Bug Fixes

* cancelling a search stops its background proof within a second ([22dbcee](https://github.com/CharlyRien/wakfu-autobuilder/commit/22dbceea47ec9c54432baa15775bb81b40348d9a))
* forced and excluded sublimations saved before the tier rename keep working ([22dbcee](https://github.com/CharlyRien/wakfu-autobuilder/commit/22dbceea47ec9c54432baa15775bb81b40348d9a))
* items with a max AP/MP/WP malus no longer hide better items from the search ([22dbcee](https://github.com/CharlyRien/wakfu-autobuilder/commit/22dbceea47ec9c54432baa15775bb81b40348d9a))
* sublimation conditions are checked at their real in-game timing (e.g. Ravage with Neutralité) ([22dbcee](https://github.com/CharlyRien/wakfu-autobuilder/commit/22dbceea47ec9c54432baa15775bb81b40348d9a))
* what's new now shows every release since the last one seen ([c1c4259](https://github.com/CharlyRien/wakfu-autobuilder/commit/c1c4259c828ac5f4c59267a167565142bce6d8e1))
* Zenith export sockets the sublimation tier the build actually uses (Ravage III, not Ravage II) ([22dbcee](https://github.com/CharlyRien/wakfu-autobuilder/commit/22dbceea47ec9c54432baa15775bb81b40348d9a))

## [1.10.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.9.1...wakfu-autobuilder-1.10.0) (2026-07-12)


### Features

* consider Lucky Charm items (Porte-bonheur) in the pet slot ([#188](https://github.com/CharlyRien/wakfu-autobuilder/issues/188)) ([8ba6b46](https://github.com/CharlyRien/wakfu-autobuilder/commit/8ba6b464e077fdf110269e5aee466372d53d5310))


### Bug Fixes

* Zenith export — whiten runes, tier-correct sublimation levels, epic/relic slots ([741d2f1](https://github.com/CharlyRien/wakfu-autobuilder/commit/741d2f1d971a87df03cc1aadae6c2d0c7ad9dba8))


### Performance Improvements

* encoding sweep verdicts + M3 dual-cut seam (MM campaign 7.1-7.7) ([2c5857f](https://github.com/CharlyRien/wakfu-autobuilder/commit/2c5857fdacb6835ab74380f10fbf12a932add505))
* MM encoding A/B seams + certifier harvest index (campaign skeleton) ([d6cfee5](https://github.com/CharlyRien/wakfu-autobuilder/commit/d6cfee5412984657f33163ab7b588441c4f8e526))

## [1.9.1](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.9.0...wakfu-autobuilder-1.9.1) (2026-07-11)


### Bug Fixes

* unreachable-target max-damage searches fall back to the soft model again (greedy emission mislabeling) ([168b4b7](https://github.com/CharlyRien/wakfu-autobuilder/commit/168b4b72bfc502ab11130df616cd8e02e40fd213))


### Performance Improvements

* most-masteries meets your targets AND proves twice as fast (hard-constraints leg) ([c41e025](https://github.com/CharlyRien/wakfu-autobuilder/commit/c41e025d259ddab8a12085d3fa78356e275c296f))

## [1.9.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.8.0...wakfu-autobuilder-1.9.0) (2026-07-11)


### Features

* 20 more sublimations the solver can pick on its own (27 → 47) ([36cfd55](https://github.com/CharlyRien/wakfu-autobuilder/commit/36cfd557c598d0977955371b057b4a102572674c))
* fill every rune socket in most-masteries, proving runes-on builds in ~1s ([540673f](https://github.com/CharlyRien/wakfu-autobuilder/commit/540673fb6cb62bffdefd0866c93f1bd742da7ba7))
* GUI quality-of-life — smarter pickers, sublimation filters, empty-slot explanations, live proof progress ([50ac8a4](https://github.com/CharlyRien/wakfu-autobuilder/commit/50ac8a42bdc9f52bee7a7481b256ded3f2d098ea))
* max-damage shows its first build instantly (greedy warm start) ([6f14cc8](https://github.com/CharlyRien/wakfu-autobuilder/commit/6f14cc860f76ebdfbea1a1b085a18971f1a21d71))
* most-masteries shows its first build instantly (greedy warm start) ([677cee0](https://github.com/CharlyRien/wakfu-autobuilder/commit/677cee0a647961ba56fd6c450aef2a3d3b43a6cf))
* sublimations now stack — multiple copies of a cumulable sublimation, up to the true in-game caps (10 normal + 1 epic + 1 relic) ([38fe9c0](https://github.com/CharlyRien/wakfu-autobuilder/commit/38fe9c0c4f2b00b23c1fa4afc14254430200672a))
* surface the "all gold" rune assumption next to the Zenith actions ([09fd22d](https://github.com/CharlyRien/wakfu-autobuilder/commit/09fd22d174470fd5b8307084fdf19e48e71428db))
* validate the search request up front and show all errors in a pop-up ([7d4c7b8](https://github.com/CharlyRien/wakfu-autobuilder/commit/7d4c7b879a4cf29ce5f26e7084ab3852b9d32a63))


### Bug Fixes

* a blank search duration now means 10 minutes, not 20 seconds ([b720dfe](https://github.com/CharlyRien/wakfu-autobuilder/commit/b720dfe1ac6f6c3f05376827a41340ffc7a992eb))
* saved builds now capture the full search request ([6f7ea73](https://github.com/CharlyRien/wakfu-autobuilder/commit/6f7ea73a87b0f84089a0e2e2e0004226de957b79))
* throttle solver progress emissions and lock precision reachable domains ([6ecd125](https://github.com/CharlyRien/wakfu-autobuilder/commit/6ecd1258db88c03f44849670743c1cb4a9e51487))
* Zenith export could put both rings on the same side ([179b02b](https://github.com/CharlyRien/wakfu-autobuilder/commit/179b02b9e8b86dadebee5a4ecfb0c9c47e711d16))


### Performance Improvements

* skip provably-dominated items per slot in the solver search ([1aa2fca](https://github.com/CharlyRien/wakfu-autobuilder/commit/1aa2fcae054ece469bb1e19fff018fe90052adc7))
* the max-damage 'proven optimal' badge now lands with the result ([6ee555d](https://github.com/CharlyRien/wakfu-autobuilder/commit/6ee555dd88def33428e75afa27c324372529bfa8))
* the search stops the moment its result is proven optimal ([c7928db](https://github.com/CharlyRien/wakfu-autobuilder/commit/c7928dba263fb18dbcd19dfabae3a211cec1f312))

## [1.8.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.7.0...wakfu-autobuilder-1.8.0) (2026-06-24)


### Features

* most-masteries maximizes Damage Inflicted, not just raw mastery ([b6a9a02](https://github.com/CharlyRien/wakfu-autobuilder/commit/b6a9a020ebc95601c21cf40cdedb94d3a22305ac))
* per-build-accurate spell damage with back/berserk scenario breakdowns ([622f29b](https://github.com/CharlyRien/wakfu-autobuilder/commit/622f29bc18d2274f32985dbe15546ebd05635275))
* per-spell damage view, up-to-4-build comparison, and translated spell/passive/sublimation text ([968916d](https://github.com/CharlyRien/wakfu-autobuilder/commit/968916dd5efc2531562484fc75b82cf1ad18cb4f))


### Bug Fixes

* max-damage boss search streams instantly and proves the optimum with runes & sublimations ([a05fea0](https://github.com/CharlyRien/wakfu-autobuilder/commit/a05fea0f1db51fc90a0ac7bd83dcd7565c27a071))

## [1.7.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.6.0...wakfu-autobuilder-1.7.0) (2026-06-23)


### Features

* **gui:** item-type icons on empty equipment slots ([a535997](https://github.com/CharlyRien/wakfu-autobuilder/commit/a535997f64364bbba7ab05e11b18b5ca2a4aedb1))
* **max-damage:** provably-optimal builds for single, boss & multi-element searches ([8923894](https://github.com/CharlyRien/wakfu-autobuilder/commit/89238940fa66176eca358b372c1ef8e3e35e4754))
* **runes:** a normal sublimation keeps the item's full rune set, and the socket pattern is always drawn ([54761dc](https://github.com/CharlyRien/wakfu-autobuilder/commit/54761dc694e5efa6d065a1bc2937a5d30a9b64d0))

## [1.6.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.5.0...wakfu-autobuilder-1.6.0) (2026-06-21)


### Features

* **assets:** extract GUI icons from the local client (gui.jar), not wakassets ([d2b00f6](https://github.com/CharlyRien/wakfu-autobuilder/commit/d2b00f68abfc4efb24714f39891a8f7ce9b635d5))
* **assets:** source itemTypes, runes, and HUD stat icons from the client gui.jar ([54f19ba](https://github.com/CharlyRien/wakfu-autobuilder/commit/54f19babde37cf1d92b8f723f1a882cdde54288d))
* **boss/gui:** boss icons in the picker rows + boss card (Lot 0 GUI) ([b4aaeb1](https://github.com/CharlyRien/wakfu-autobuilder/commit/b4aaeb1d0549e80519fa3fb291e74db63dc5b9a4))
* **boss/gui:** boss picker — target a boss, auto-fill its resistances (Lot 0 GUI) ([148fb9a](https://github.com/CharlyRien/wakfu-autobuilder/commit/148fb9a41c7cc1dfcecb7e5a35520096c29f32e0))
* **boss/gui:** boss-only picker; drop the redundant element/resistance inputs ([8607bf3](https://github.com/CharlyRien/wakfu-autobuilder/commit/8607bf3a2bb0280b6ffa427875528e46a897de97))
* **damage:** bi-element CP-SAT objective (Lot 2 M1) ([5c220a8](https://github.com/CharlyRien/wakfu-autobuilder/commit/5c220a89a0f46ee8804b7ca06694e832c846dc4d))
* **damage:** bi-element search — enumeration, honest scoring & display (Lot 2 M2 + 2e-f) ([9afd3b5](https://github.com/CharlyRien/wakfu-autobuilder/commit/9afd3b53fa2ce312ccaa6bff916dc45b5af2d42d))
* **damage:** coherence floor — survivability soft-floor + role presets (Lot 5) ([405fdea](https://github.com/CharlyRien/wakfu-autobuilder/commit/405fdea8af84cfd0fd74ad333b92ed58d54916e2))
* **damage:** single-target per-turn cast cap (fold maxCastPerTarget) ([ca71fb6](https://github.com/CharlyRien/wakfu-autobuilder/commit/ca71fb679e2ddd75a369ab92281c9c502c084b83))
* **data:** source monsters & sublimations from bdata + CDN (1.92.1.58) ([34e60e6](https://github.com/CharlyRien/wakfu-autobuilder/commit/34e60e6b7d2838e567fc0f8dd709b9340a24f4b7))
* **data:** source runes.json from the CDN items.json (not hand-maintained) ([7403cb4](https://github.com/CharlyRien/wakfu-autobuilder/commit/7403cb42d189ba4c6af2a9d9ca43f6f59b9c759c))
* **gui:** fit all 14 paperdoll slots on screen with uniform cards ([a86951c](https://github.com/CharlyRien/wakfu-autobuilder/commit/a86951c424e24c1ab8d92d750936454ae9bc868a))
* **gui:** persist the chosen UI language across launches ([ae4c3e2](https://github.com/CharlyRien/wakfu-autobuilder/commit/ae4c3e24165792768f395d5185a7592560537844))
* **passives:** player passive loadout — solver fold + GUI display with icons (Lot 4) ([42f3b1d](https://github.com/CharlyRien/wakfu-autobuilder/commit/42f3b1d0b4c7a28db53da1483a9cbee440865dcc))
* **rotation:** bound spell rotations by real per-turn cast limits + extract WP cost ([9397d8e](https://github.com/CharlyRien/wakfu-autobuilder/commit/9397d8e0d68278a419c0cc4ad27058bb45039333))
* **spells:** level-aware spell damage from bdata (per-level formula) ([5a74aad](https://github.com/CharlyRien/wakfu-autobuilder/commit/5a74aad582ce0c200dce12146b17ef4fbe2f5918))
* **subli:** export sublimations to Zenith (socketed like runes) ([2ee29b5](https://github.com/CharlyRien/wakfu-autobuilder/commit/2ee29b54d1773fecd16fe28d1614098b9c3244fb))
* **subli:** model sublimations in the CP-SAT solver + CLI flags ([a80c811](https://github.com/CharlyRien/wakfu-autobuilder/commit/a80c811819dff612c6d5e3038b2d71d97ffbf5be))
* **subli:** per-item forced runes + GUI polish (searchable sub picker, panel reorg) ([c047809](https://github.com/CharlyRien/wakfu-autobuilder/commit/c047809f1f295386710a943c3213c8f28657b32b))
* **subli:** per-sublimation max-stack from the bdata State table (67) ([a9f395a](https://github.com/CharlyRien/wakfu-autobuilder/commit/a9f395a243d18c35c4a6a5f1c7c3c44588a1ec44))
* **subli:** research + generate the sublimations data resource (Lot 3) ([2e6b1e5](https://github.com/CharlyRien/wakfu-autobuilder/commit/2e6b1e5ec18eda9140bc44873cc55da548480291))
* **subli:** tie sublimations to carrier items, surface them in the GUI, cap the sheet ([977dc8c](https://github.com/CharlyRien/wakfu-autobuilder/commit/977dc8cc02943e6331da5dc253e81adc8f5c24b2))


### Bug Fixes

* **cli:** graceful message when search emits no build ([757d176](https://github.com/CharlyRien/wakfu-autobuilder/commit/757d176ef009acdad7c77615eac9aadc765298a4))
* **damage:** gate max-damage probing + millisecond solver time budget ([5207d3e](https://github.com/CharlyRien/wakfu-autobuilder/commit/5207d3e33819002cd7b5495a83d0d58397857264))
* **gui:** show the % match meter only in precision mode ([6974cba](https://github.com/CharlyRien/wakfu-autobuilder/commit/6974cbaa35d6bbc0f6854e268364a4d2d5d0c00f))

## [1.5.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.4.0...wakfu-autobuilder-1.5.0) (2026-06-16)


### Features

* **boss:** CLI boss mode — pick a boss, auto-pick the best element ([489c164](https://github.com/CharlyRien/wakfu-autobuilder/commit/489c164724db0ed6d040e6b514714be9da21d81e))
* **gui:** class (breed) artwork — breedId mapping, assets, resolver ([207e102](https://github.com/CharlyRien/wakfu-autobuilder/commit/207e102518cd7a495ff1300590dc34b7cbd60b47))
* **gui:** show app and game-data versions in the footer ([320ccd4](https://github.com/CharlyRien/wakfu-autobuilder/commit/320ccd4e212b88e0088aab1345f7be2cf43b7efb))
* **gui:** TopBar — polish, responsive Direction-B wrap, search loader ([b4810af](https://github.com/CharlyRien/wakfu-autobuilder/commit/b4810af9138c3292017d296749603dcecdcc235b))


### Bug Fixes

* **gui:** build-card "Charger" button no longer truncates ([df1a87e](https://github.com/CharlyRien/wakfu-autobuilder/commit/df1a87eb11738b61736fb0167aba75add4ee3af0))

## [1.4.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.3.0...wakfu-autobuilder-1.4.0) (2026-06-14)


### Features

* **gui:** import/export builds via the clipboard ([76af733](https://github.com/CharlyRien/wakfu-autobuilder/commit/76af7336a3a0cdc29cc08ca0930d6454cdecc6b3))
* **runes:** surface the rune enchantment level and round-trip runes through save/clipboard ([313d750](https://github.com/CharlyRien/wakfu-autobuilder/commit/313d750894c4cb739d602ef05a3d9ceff0f5a754))


### Bug Fixes

* **enchant:** cap rune/shard level by item level, not character level ([3691874](https://github.com/CharlyRien/wakfu-autobuilder/commit/36918746573f88e1504d8416a5ebf80e3e3b6dbe))
* **engine:** leave one CPU core free during CP-SAT search ([11eb0d0](https://github.com/CharlyRien/wakfu-autobuilder/commit/11eb0d01b65cca31f3b83e8a7f67d0e615292c38))
* **gui:** keep the search progress bar alive during a search ([1a6bbe2](https://github.com/CharlyRien/wakfu-autobuilder/commit/1a6bbe28fd867a246bacd1fdc68374d043e27b55))

## [1.3.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.2.0...wakfu-autobuilder-1.3.0) (2026-06-13)


### Features

* allow duplication of build ([fdffc37](https://github.com/CharlyRien/wakfu-autobuilder/commit/fdffc37cc2d1351e1997d2e75f570b861bb606af))
* **gui:** organize the build library (cards · sort · filter · group · tags · folders) ([5aaf898](https://github.com/CharlyRien/wakfu-autobuilder/commit/5aaf898008c2a2fe464399cdff69ff3447105256))


### Bug Fixes

* **gui:** keep priority-meter clicks bound to their row across add/remove ([#147](https://github.com/CharlyRien/wakfu-autobuilder/issues/147)) ([c663eb2](https://github.com/CharlyRien/wakfu-autobuilder/commit/c663eb2785f5ffc9f97a26d123dc5cc83762fde1))
* **levels:** reject min &gt; max level instead of returning a nonsense build ([d0f6cd7](https://github.com/CharlyRien/wakfu-autobuilder/commit/d0f6cd739adfeeb2cd8142245331d4f4710fc736))
* **test:** eliminate BuildSearchModelE2ETest race condition on CI ([#144](https://github.com/CharlyRien/wakfu-autobuilder/issues/144)) ([2178b51](https://github.com/CharlyRien/wakfu-autobuilder/commit/2178b51f8e1c85db3ae5ec4e24d97f8095598910))

## [1.2.0](https://github.com/CharlyRien/wakfu-autobuilder/compare/wakfu-autobuilder-1.1.0...wakfu-autobuilder-1.2.0) (2026-06-11)


### Features

* **engine:** overshoot tie-breaker for most-masteries (re [#126](https://github.com/CharlyRien/wakfu-autobuilder/issues/126)) ([#132](https://github.com/CharlyRien/wakfu-autobuilder/issues/132)) ([3801579](https://github.com/CharlyRien/wakfu-autobuilder/commit/3801579834dee5db7a161bb5027430c33dcadd73))
* **gui:** in-app "What's new" dialog fed by the release-please changelog ([a7c5f13](https://github.com/CharlyRien/wakfu-autobuilder/commit/a7c5f133bbfb773c03cdeb804b9768a9e1c9aaf0))
* runes (enchantments) — Phase 1 (engine socket-fill + tooltip) ([#133](https://github.com/CharlyRien/wakfu-autobuilder/issues/133)) ([db0a563](https://github.com/CharlyRien/wakfu-autobuilder/commit/db0a563c42d27a874ede8b81e522be6cc5f6c237))


### Bug Fixes

* **startup:** eliminate the macOS startup freeze via an extract-once OR-Tools native cache ([#136](https://github.com/CharlyRien/wakfu-autobuilder/issues/136)) ([ae87c3f](https://github.com/CharlyRien/wakfu-autobuilder/commit/ae87c3f099df60b38d7f2f9c8caafd3814a264eb))

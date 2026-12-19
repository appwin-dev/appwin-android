# Changelog - Appwin SDK for Android

Versions follow [semantic versioning](https://semver.org).

Each Appwin artefact versions independently: a fix here does not move the iOS,
Flutter or React Native SDK. All four numbers live in one place, `version.json`
in the monorepo, and the release script derives every manifest and every
cross-artefact pin from it.

## 1.5.1

- Community: an image added to a post or a comment is sent with its width and height, measured on the downsized upload, as iOS does. Without them the feed framed it at 4:3 and cropped its sides (a 3:1 banner lost most of itself) for everyone who viewed it. No public API change.

## 1.5.0

- Community and Support labels follow the member's language: the `language` passed to `identify` / `updateUser` (an app with its own language picker, on a phone set to another one) wins over the phone's when the SDK ships it (English, French), otherwise the phone's language as before. It is kept on the device, cleared on logout or when another member is identified, and a change shows without a restart. No public API change.
- First Android version on Maven Central since 1.3.0: 1.3.1 and 1.4.1 were tagged but refused by Maven Central (monthly file quota), so their changes (a comment under each feed post, clickable links, video compression in the composer) ship here. Each release now uploads md5 and sha1 checksums only (210 files instead of 350).

## 1.4.1

- Community: a video picked in the composer is compressed before upload. Over 15 MB it is re-encoded to H.264, 720p on its longest side, 30 fps (Media3 Transformer, a new dependency of `appwin-community`): about 25 MB a minute, so a 4K camera video no longer hits the 75 MB limit. If compression fails, the original goes up as before. No public API change.

## 1.4.0

**A/B tests: read the variant the dashboard picked for this device.**

- `AppwinCore.experiments.variant(key)` answers the variant of a test (`"control"`, `"test"`...), and `AppwinCore.experiments.config<T>(key)` decodes its JSON payload into your own `@Serializable` type (or `config(key, serializer)`). Both are `suspend`.
- Values are fetched at `configure`, cached on the device, and frozen for the session: a screen never switches variant while it is shown, and a change made in the dashboard applies at the next launch. The very first launch waits about 1.5 s for the answer, then falls back.
- Offline, on an error or for an unknown key, both return `null`: keep your own default (the control). Never a crash.
- The first read of a test in a session records an `experiment_exposure` event `{ key, variant }`, the exposure the dashboard counts its results on (the name is now reserved: `track` refuses it). Every event sent while the device is in a test also carries `$feature/<key> = <variant>`.
- New API only, no breaking change.

## 1.3.1

- Community: under each post, the feed shows one comment, the most liked or else the latest, as in the thread: like it in place, or tap it (or « Reply ») to open the post. Links in posts and comments are styled and open on tap. Against a server without it, the feed looks as before. No public API change.

## 1.3.0

**Community: post from your own screen.**

- `AppwinCommunity.createPost(text, images, groupId)` publishes a post as the current member from a screen your app draws (an end-of-workout share card, say), without opening the feed. Text is required; up to 10 images (`ByteArray`), downsized to 1600 px before upload. The post goes through the same moderation as one written in the feed and returns a `CommunityCreatedPost` (`id`, `status`: `PUBLISHED`, `PENDING_REVIEW` or `REMOVED`). A mounted feed refreshes to show it.

## 1.2.1

- Community: back from a post opened in Notifications, the inbox keeps its entries and its scroll instead of reloading its first page at the top. No public API change.
- The session init sends the Google Play account country when the app already ships Play Billing (`com.android.billingclient`), read through `getBillingConfigAsync`; nothing otherwise. Core does not add Play Billing to your app. No public API change.

## 1.2.0

**Community: the bell opens an inbox.**

- The bell is always there, for every member. Its badge counts unread activity and sanctions, and it opens Notifications: the sanctions to acknowledge at the top, then the activity on the member's posts and comments (comments, replies, likes and votes, grouped), paginated.
- A tap opens the post, or the reply thread for a reply; going back returns to the inbox.
- The tab's badge clears once the notifications are seen in the inbox, no longer when the feed opens. Opening the feed no longer marks sanctions as read: each one waits for its « Got it ».
- A post counts a view each time it appears on screen, as on iOS.
- The « on hold » screen reads « Back soon » / « On revient vite » when the API serves no text.
- No public API change.

## 1.1.0

**A paused Grow subscription no longer takes the screens away.**

- `AppwinPause(since, title, message)` is new, read beside the verdict: `AppwinCore.pause(product)`, `AppwinSupport.pause`, `AppwinCommunity.pause`.
- While the organisation's subscription is paused, `initialize()` stays `Ready` and the Support and Community screens show an « on hold » screen with the text the API serves, in the device language (the SDK's own strings when the text is empty). `AppwinInitStatus` gains no entry, so a host's `when` still compiles.
- Inside the SDK a pause counts as « not ready »: no push registration, no watcher, no `identify`, and no post opened from a notification.
- Internal additions for the Flutter and React Native bridges and the SDK's own tests, under `@AppwinInternalApi`, outside the studios' API.

## 1.0.0

**Stable release.** The public API is stable from now on and follows semantic versioning: no breaking change before 2.0.0. The symbols deprecated during 0.x keep compiling and working through 1.x.

- Community: the comment bar stays above the keyboard when the SDK runs inside a Flutter app, and a post and its comments refresh without going back to the feed.

## 0.16.0

**`AppwinCore.track` and consent per purpose.** One call for every product.

- `AppwinCore.track("purchase", mapOf("value" to 9.99))` is public and is the one way to describe what happened: it reaches Analytics, journeys and the ad networks, according to consent. `AppwinAnalytics.track` and `AppwinNotifications.trackEvent` still work, deprecated, and go through the same stream.
- `AppwinCore.setConsent(ConsentState.DENIED, ConsentPurpose.MARKETING)`: three purposes, `analytics`, `marketing` and `advertising`, granted by default. Without a purpose, `setConsent(state)` sets the three. `UNKNOWN` keeps events on the device until the answer. If no purpose is granted, nothing is sent and the local queue is emptied. Every event is sent once, with the purposes granted at that moment.
- `ConsentState` replaces `AnalyticsConsent`. **Breaking for Java and compiled libraries:** `AnalyticsConsent` is a deprecated Kotlin `typealias`, so Kotlin code keeps compiling, but a Java caller of `AnalyticsConsent` and a library compiled against 0.15.0's `setConsent(AnalyticsConsent)` must move to `ConsentState`. A consent refused in 0.15.0 stays refused on the three purposes.
- `advertising` is a purpose of the event stream only. It is separate from `AppwinAttribution.setAdvertisingConsent`, which stays the only switch for the IDFA / GAID and the ad networks (unchanged).
- A refusal through `AppwinCore.setConsent` also purges the recorded session replay.
- Automatic events, sent by Core without the studio: `app_install`, `app_update`, `app_open`, `app_background`, `session_start` / `session_end`, `screen_view`, `install_referrer` (Android, once), `push_opt_in` and `push_opened`. `app_open`, `app_background`, `push_opt_in` and `push_opened` are reserved names: `track` ignores them with a log.
- `configure` starts the event pipeline and the lifecycle whichever products are installed: an app with only Notifications or Support now gets sessions and automatic events. There is one lifecycle observer, in Core.
- An app that had none of the old install flags (Notifications or Support only, upgraded) and whose device was already known emits `app_update`, not `app_install`. An app that already had Analytics or Attribution emits no `app_install` again.
- `push_opt_in` is now sent once per install, on iOS and Android. A device that was already opted in before the upgrade does not re-send it: journeys on `push_opt_in` won't fire for existing users. A grant through the studio's own permission prompt on an already-known device is not counted.
- `AppwinNotifications.start()` keeps its role (ask for push permission, show in-app messages) but no longer observes the lifecycle nor sends `session_start`. `trackEvent(APP_OPEN)`, `APP_BACKGROUND`, `SESSION_START` and `PUSH_OPT_IN` now send nothing.
- No more request to `/api/sdk/notifications/v1/events` from this SDK: events go to `/api/sdk/v1/events`.

**Two things to tell your studios**

- A journey triggered on `session_start` now starts when the customer comes back after 30 minutes away, not on every process launch. Notifications no longer sends its own `session_start` at `start()`: sessions are real ones (30 minutes of inactivity or 24 hours of age), owned by Core.
- A custom `eventName` that does not match `^[a-z][a-z0-9_]{0,63}$` (for example `OnboardingFinished` or `level-complete`) is no longer sent by `trackEvent`: it is dropped, with a log in debug builds only. Rename the event, and the trigger of the journey that listens to it, to a `snake_case` name. Properties are now limited to 20 keys, and string values are cut at 256 characters.
- Calling both `AppwinCore.track("purchase")` and the deprecated `AppwinNotifications.trackEvent(PURCHASE)` counts the purchase twice: remove the old call. The SDK does not de-duplicate, each call is one event.

# Changelog

## 0.4.1 — 2026-12-10

- Complete sign-in without fetching the remaining conversation history pages.
- Keep account changes and bridge replies tied to the native session that started them.
- Renew the support token once when requests overlap and recover the realtime feed after a stalled connection.
- Fetch the conversation list from the API and catch up messages received during the first history read.

## 0.4.0 — 2026-12-09

- `Cluefolk.openChat(activity, category, message)` replaces `openConversation`: it opens the player's chat (the active conversation, or a new message) with an optional preselected category and a prefilled message. `open(activity)` still opens the home screen, and a tapped notification opens the chat.
- Links in the team's replies open in the browser, outside the game; only `http` and `https` links are opened.
- `loginWithIdentity` keeps the current session until the new one is ready, so a failure leaves it as it was, and completes without a request when the player is already signed in as the token's `sub`.
- The identity provider is asked once when support opens for an anonymous player. Without a provider the SDK no longer waits 15 seconds for a token; `onCluefolkIdentityTokenRequired` and `completeIdentityToken` are removed.
- When the anonymous history merges into the signed-in account, drafts and image previews on the device move with it. `logout()` deletes only the signed-out account's local data.
- Conversation statuses are `new`, `active`, `awaiting_confirmation` and `resolved` (bridge protocol 3).
- Unity: `UnityBridge.openChat(category, message)` replaces `openConversation`.
- Recover local data transfers using device-bound server receipts, and discard pending replies from a previous player after a switch.
- Restore Android builds on Unity 2022.3 with Kotlin 1.8 metadata and compatible AndroidX dependencies.

## 0.3.2 — 2026-11-03

- Validate appearance values and embedded images before parsing or WebView decoding; reject excessive dimensions and pixel counts.
- Enforce bridge payload types and bound identity provider requests to 15 seconds.
- Keep attachment previews bounded while preserving JPEG orientation and WebView compatibility.
- Lock dependencies and verify plugin, dependency and metadata SHA-256 checksums in strict mode.

## 0.3.1 — 2026-11-02

Support screen updates.

- Replies are signed with the operator's first name, for example "Anna · Support team", once the operator sets a name; otherwise "Support team".
- Delivery shows as compact ticks next to the time: one when sent, two when delivered, two at full strength once read.
- Inside a conversation the message box no longer shows the player ID.
- The "Talk to the team" button rests at the bottom of the home screen.

## 0.3.0 — 2026-11-02

First public release.

- Published to Maven Central as `com.cluefolk:android-sdk`.
- Games can compile with `compileSdk` 34 and Android Gradle Plugin 7.4 (Unity 2022.3): the SDK uses AndroidX Activity 1.9.3, Core 1.13.1 and WebKit 1.12.1.
- `Cluefolk.VERSION` gives the SDK version.
- The built-in support screen reads conversation fields from the project configuration.

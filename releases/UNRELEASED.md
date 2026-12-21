# Nostos for Android · In development

Home opens with Beacon and a quiet microphone. Tap the composer to write, dictate an editable draft, or tap Beacon to talk. Voice and text share one conversation.

## What changed

- Start with one server address. Review model roles and voices, run optional checks for each service, or set up just the parts you use. Advanced settings keep separate routes and credentials available.
- Choose a default profile for new chats and the Android assistant. Saved chats keep their own server. Review the destination before carrying context across servers.
- Search across models, change supported thinking levels, add files or photos, and edit or regenerate answers in a branch. Pin or archive chats from the full-screen conversation list.
- Rotate while editing a draft to keep the selected word or cursor position. A dismissed keyboard stays closed.
- Start a temporary chat from the arrow beside **New chat**. It stays out of history even when you change the default server before typing. With **Temporary by default** on, ending a session keeps the next chat temporary.
- Switch between listening, push-to-talk and typing. Adjust pauses, test the microphone locally, use captions and interrupt a reply. The call explains which step failed and waits for your next action.
- Voice calls ask for brief answers to simple questions. Ask for more detail or turn off **Brief spoken replies** under **Voice & dictation**. Custom instructions and JSON formats take priority.
- Some speech failures now offer **Hear reply in parts**. You can listen without repeating a tool action or turning the microphone back on. For future replies, enable **Split long replies** in **Speech output**. Each reply can use up to eight requests, which may cost more.
- Compare native charts, tables and choices during a call or in the assistant. Only your last explicit choice goes with your next message. No network request is sent when you tap an option.
- Replay saved assistant audio offline. When you lower the storage limit, review how many of the oldest recordings would be removed before confirming. Set it to zero to stop saving clips. Microphone audio is never archived.
- The new copper and amber Beacon responds to captured sound and playback. Light, dark and system themes extend to the assistant. Small windows keep editing controls above the keyboard.

## Permissions and upgrades

**Review your tool settings.** YOLO is off by default. With it off, every enabled action beyond local display requires a decision. Approve by touch or voice during a configured call. With it on, all enabled actions run automatically, including external tools and page requests. Conversation restrictions still apply.

When you hear an approval question, the microphone listens for a decision for up to eight seconds, even in push-to-talk mode. Check the proposed action on screen. An unclear answer leaves it waiting for a tap.

Leaving the app or closing the assistant with an unanswered approval stops the turn. To decline the action and let the model continue, tap **Deny**.

If Android silences the microphone during a call, the call ends. Restoring microphone access leaves recording off until you start again.

New profiles use a slightly longer pause after speech to keep longer questions together. Updates preserve your current timing, which may appear under **Custom**. To try the new 960 ms pause, choose **Voice & dictation → Pause & sensitivity → Balanced**. Use **Test listening** to check it on the phone.

If local history won’t open, Nostos keeps the database in place. You can check the phone’s available storage and try again. Clearing app data or uninstalling would erase local conversations and settings.

Existing conversations and credentials migrate locally on an update signed with the distribution key. No published update is included here. Debug builds install separately, so they cannot open the signed app’s storage.

See [Getting started](../README.md), [voice and server compatibility](../docs/capabilities.md), [privacy](../docs/privacy.md) and [tests](../docs/testing.md).

# The states of a video in Archivist

"You" means only your tap makes it happen. "App" means it happens by itself.

## The whole queue

| State | What you see | How it starts | How it ends |
| --- | --- | --- | --- |
| Running | Nothing special | Default | You tap Pause in the notification |
| Paused | "You paused the queue" with Resume, in the queue, on Home and in the notification | You: Pause in the notification | You: Resume, Compress now, Compress tonight, or "Resume tonight" in the evening notification |

While the queue is paused nothing starts, and no video changes its own state.

## One video

| State | Label | How it gets there | Ways out |
| --- | --- | --- | --- |
| Waiting | The reason: "Waiting until tonight", "Waiting for the charger", "Waiting until the phone is left alone", "Waiting for its turn", "Waiting for you to check finished videos", "Not set to run tonight". A half-done one adds "37 % done" | You add it, or the app finds it. A half-done one returns here when the phone is picked up (app) and goes first next time | App: starts compressing. You: pause, remove, Compress now |
| Compressing | "Compressing", time left | App | App: done, skipped, or back to Waiting. You: pause, remove |
| Paused | "Paused by you" | You: Pause on that video | You: Resume, remove, move to tonight |
| To check | "Done, saves ..." under To check | App: compression finished | You: replace it or keep the original |
| Being replaced | "Being replaced" | You: replace | App: replaced. Interrupted: "Repair" in Review |
| Replaced | "Replaced" in History | App | You: Restore, while the original is kept |
| Restoring | "Putting the original back" | You: Restore | App: restored. Interrupted: "Try again" in History |
| Restored | "Original restored" | App | You: compress it again from History |
| Kept original | "You kept the original" | You | You: compress it again from History |
| Not compressed | The reason it was skipped, or "You removed it" | App (would hardly shrink, or an error) or you (remove) | You: "Try tonight" or "Compress anyway". App: tries again in the evening after a passing problem or a full phone |

package tv.own.owntv.features.askai

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** GoatTV Test only: `am broadcast` with extras data (the push message's custom data), title and body, in place of a push message. */
class AskAiAnnouncementTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) =
        PrefsAskAiAnnouncementStore.received(context, intent.getStringExtra("data"), intent.getStringExtra("title"), intent.getStringExtra("body"))
}

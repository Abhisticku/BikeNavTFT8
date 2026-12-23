package com.bikenav.tft;
import android.app.Notification;
import android.service.notification.*;

public class Alerts extends NotificationListenerService {
    static volatile String text = "";
    static volatile long until;
    static volatile String callKey;

    public void onNotificationPosted(StatusBarNotification s) {
        Notification n = s.getNotification();
        boolean call = Notification.CATEGORY_CALL.equals(n.category);
        boolean msg = Notification.CATEGORY_MESSAGE.equals(n.category);
        CharSequence who = n.extras.getCharSequence(Notification.EXTRA_TITLE);
        if (!(call || msg) || who == null) return;
        text = (call ? "Call: " : "Msg: ") + who;   // sender only, never the message
        until = System.currentTimeMillis() + (call ? 45000 : 6000);
        if (call) callKey = s.getKey();
    }
    public void onNotificationRemoved(StatusBarNotification s) {
        if (s.getKey().equals(callKey)) until = 0;
    }
}

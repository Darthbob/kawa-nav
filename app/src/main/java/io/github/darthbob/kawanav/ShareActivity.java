package io.github.darthbob.kawanav;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * Takes a place shared with KawaNav (Google Maps' Share, a {@code geo:} link opened with
 * KawaNav) and opens the route planner on it in KawaNav's own task. Shows nothing itself.
 */
public class ShareActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent in = getIntent();
        String text = null;
        if (in != null && Intent.ACTION_SEND.equals(in.getAction())) {
            CharSequence t = in.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (t != null) text = t.toString();
            String subject = in.getStringExtra(Intent.EXTRA_SUBJECT);
            // some apps put the place's name in the subject only
            if (text != null && subject != null && SharedPlace.name(text) == null) text = subject + "\n" + text;
        } else if (in != null && in.getData() != null) {
            text = in.getDataString();
        }
        if (text != null && !text.trim().isEmpty()) {
            Logger.init(this);
            Logger.log("Share: a place was shared with KawaNav");
            startActivity(new Intent(this, PlannerActivity.class)
                    .putExtra(PlannerActivity.EXTRA_SHARED, text)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
        }
        finish();
    }
}

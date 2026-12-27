package com.winlator.container;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;

/** Config values that only apply to one launch, with the saved values they stand in for. */
class LaunchOverrides {
    /** The saved values by key, JSONObject.NULL where the config didn't have the key. */
    private final JSONObject saved = new JSONObject();
    /** What the container has for the overridden keys after loading them; it may normalize values. */
    private JSONObject loaded = new JSONObject();

    /** Replaces the values in data. */
    LaunchOverrides(JSONObject data, JSONObject overrides) throws JSONException {
        for (Iterator<String> it = overrides.keys(); it.hasNext(); ) {
            String key = it.next();
            saved.put(key, data.has(key) ? data.get(key) : JSONObject.NULL);
            data.put(key, overrides.get(key));
        }
    }

    void setLoaded(JSONObject data) {
        loaded = data;
    }

    void putSavedValues(JSONObject data) throws JSONException {
        for (Iterator<String> it = saved.keys(); it.hasNext(); ) {
            String key = it.next();
            if (saved.isNull(key)) data.remove(key);
            else data.put(key, saved.get(key));
        }
    }

    void forgetEdited(JSONObject current) {
        ArrayList<String> edited = new ArrayList<>();
        for (Iterator<String> it = saved.keys(); it.hasNext(); ) {
            String key = it.next();
            if (!String.valueOf(current.opt(key)).equals(String.valueOf(loaded.opt(key)))) edited.add(key);
        }
        for (String key : edited) saved.remove(key);
    }
}

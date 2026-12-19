package com.phonecam.app;

import android.hardware.camera2.CameraMetadata;

import org.json.JSONArray;
import org.json.JSONObject;

/** Camera settings shared by the phone UI and the PC. Values are clamped to the camera's caps when applied. */
class CamSettings {
    static final String[] AWB_NAMES = {"auto", "daylight", "cloudy", "shade", "fluorescent", "warm-fluorescent", "incandescent", "twilight"};
    static final String[] ANTIBAND_NAMES = {"auto", "50hz", "60hz", "off"};

    String res = "720p";
    int aeComp = 0;                 // in the camera's EV steps
    boolean aeLock = false;
    boolean manualExposure = false;
    int iso = 400;
    long shutterNs = 16_666_667L;   // 1/60 s
    String focus = "auto";          // auto | point | manual
    float focusDistance = 0f;       // diopters, 0 = infinity
    float[] point;                  // tap point, 0..1 of the un-rotated image
    String awb = "auto";
    boolean torch = false;
    boolean lowLight = false;
    String antiband = "auto";
    float zoom = 1f;
    boolean stabilization = false;

    static int awbMode(String name) {
        switch (name) {
            case "daylight": return CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT;
            case "cloudy": return CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT;
            case "shade": return CameraMetadata.CONTROL_AWB_MODE_SHADE;
            case "fluorescent": return CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT;
            case "warm-fluorescent": return CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT;
            case "incandescent": return CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT;
            case "twilight": return CameraMetadata.CONTROL_AWB_MODE_TWILIGHT;
            default: return CameraMetadata.CONTROL_AWB_MODE_AUTO;
        }
    }

    static int antibandMode(String name) {
        switch (name) {
            case "50hz": return CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ;
            case "60hz": return CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ;
            case "off": return CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF;
            default: return CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO;
        }
    }

    /** Applies one change from the UI or the PC. Returns false for unknown keys or bad values. */
    boolean set(String key, Object v) {
        try {
            switch (key) {
                case "res": res = "1080p".equals(v) ? "1080p" : "720p"; return true;
                case "ae_comp": aeComp = ((Number) v).intValue(); return true;
                case "ae_lock": aeLock = (Boolean) v; return true;
                case "exposure": manualExposure = "manual".equals(v); return true;
                case "iso": iso = ((Number) v).intValue(); return true;
                case "shutter_ns": shutterNs = ((Number) v).longValue(); return true;
                case "focus":
                    String f = String.valueOf(v);
                    if (!f.equals("auto") && !f.equals("manual") && !f.equals("point")) return false;
                    focus = f;
                    if (!f.equals("point")) point = null;
                    return true;
                case "focus_distance": focusDistance = ((Number) v).floatValue(); focus = "manual"; point = null; return true;
                case "awb": awb = String.valueOf(v); return true;
                case "torch": torch = (Boolean) v; return true;
                case "low_light": lowLight = (Boolean) v; return true;
                case "antiband": antiband = String.valueOf(v); return true;
                case "zoom": zoom = ((Number) v).floatValue(); return true;
                case "stab": stabilization = (Boolean) v; return true;
                default: return false;
            }
        } catch (ClassCastException e) {
            return false;
        }
    }

    /** Lens-specific values don't carry over to another lens. */
    void resetForNewCamera() {
        focus = "auto";
        point = null;
        zoom = 1f;
        torch = false;
    }

    void resetAll() {
        CamSettings d = new CamSettings();
        aeComp = d.aeComp; aeLock = d.aeLock; manualExposure = d.manualExposure; iso = d.iso; shutterNs = d.shutterNs;
        focus = d.focus; focusDistance = d.focusDistance; point = null; awb = d.awb; torch = d.torch;
        lowLight = d.lowLight; antiband = d.antiband; zoom = d.zoom; stabilization = d.stabilization;
    }

    boolean isDefault() {
        return aeComp == 0 && !aeLock && !manualExposure && "auto".equals(focus) && "auto".equals(awb) && !torch
                && !lowLight && "auto".equals(antiband) && zoom == 1f && !stabilization;
    }

    JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("res", res).put("ae_comp", aeComp).put("ae_lock", aeLock)
                    .put("exposure", manualExposure ? "manual" : "auto").put("iso", iso).put("shutter_ns", shutterNs)
                    .put("focus", focus).put("focus_distance", focusDistance)
                    .put("point", point == null ? JSONObject.NULL : new JSONArray().put(point[0]).put(point[1]))
                    .put("awb", awb).put("torch", torch).put("low_light", lowLight).put("antiband", antiband)
                    .put("zoom", zoom).put("stab", stabilization);
        } catch (Exception ignored) { }
        return o;
    }

    void load(String json) {
        if (json == null) return;
        try {
            JSONObject o = new JSONObject(json);
            for (String k : new String[]{"res", "ae_comp", "ae_lock", "exposure", "iso", "shutter_ns", "focus",
                    "focus_distance", "awb", "low_light", "antiband", "zoom", "stab"}) {
                if (o.has(k)) set(k, o.get(k));
            }
            JSONArray p = o.optJSONArray("point");
            if ("point".equals(focus) && p != null) point = new float[]{(float) p.getDouble(0), (float) p.getDouble(1)};
            else if ("point".equals(focus)) focus = "auto";
        } catch (Exception ignored) { }
    }
}

package com.local.o2test;

import java.util.Locale;

public class O2Parser {

    public static class ParseResult {
        public int spo2;
        public int hr;
        public float pi;
        public int battery;
        public boolean isFingerOn;

        public ParseResult(int spo2, int hr, float pi, int battery, boolean isFingerOn) {
            this.spo2 = spo2;
            this.hr = hr;
            this.pi = pi;
            this.battery = battery;
            this.isFingerOn = isFingerOn;
        }
    }

    public static ParseResult parse(byte[] data) {
        if (data == null || data.length < 15) {
            return new ParseResult(0, 0, 0f, 0, false);
        }

        if ((data[0] & 0xFF) == 0x55) {
            int rawSpo2 = data[7] & 0xFF;
            int rawHr = data[8] & 0xFF;

            int battery = (data.length > 14) ? (data[14] & 0xFF) : 0;

            int rawPi = (data.length > 16) ? (data[16] & 0xFF) : ((data.length > 10) ? (data[10] & 0xFF) : 0);
            float pi = rawPi / 10.0f;

            boolean isFingerOn = (rawSpo2 > 0 && rawSpo2 <= 100) && (rawHr > 0 && rawHr < 250);

            int spo2 = isFingerOn ? rawSpo2 : 0;
            int hr = isFingerOn ? rawHr : 0;

            return new ParseResult(spo2, hr, pi, battery, isFingerOn);
        }

        return new ParseResult(0, 0, 0f, 0, false);
    }

    public static String bytesToHex(byte[] bytes) {
        if (bytes == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02X ", b));
        }
        return sb.toString().trim();
    }

    public static String formatFrameDiagnostics(byte[] data) {
        if (data == null || data.length == 0) {
            return "frame=null/empty";
        }
        int len = data.length;
        int header = data[0] & 0xFF;

        StringBuilder bodySlice = new StringBuilder();
        for (int idx = 6; idx <= 19; idx++) {
            if (idx > 6) {
                bodySlice.append(' ');
            }
            if (len > idx) {
                bodySlice.append(String.format(Locale.US, "[%d]=%d", idx, data[idx] & 0xFF));
            } else {
                bodySlice.append(String.format(Locale.US, "[%d]=-1", idx));
            }
        }

        return String.format(
                Locale.US,
                "len=%d hdr=0x%02X %s hex=[%s]",
                len, header, bodySlice.toString(), bytesToHex(data)
        );
    }
}

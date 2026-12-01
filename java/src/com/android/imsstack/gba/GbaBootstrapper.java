/*
 * Copyright (C) 2026 Tomas Kovacik
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.imsstack.gba;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.TelephonyNetworkSpecifier;
import android.telephony.TelephonyManager;
import android.text.TextUtils;
import android.util.Base64;
import android.util.SparseArray;

import com.android.imsstack.util.ImsLog;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Ub interface client (3GPP TS 24.109) performing GBA_ME bootstrapping with USIM AKA, and
 * Ks_NAF derivation (3GPP TS 33.220 Annex B).
 */
class GbaBootstrapper {
    private static final int HTTP_TIMEOUT_MS = 15000;
    private static final int NETWORK_TIMEOUT_MS = 10000;
    private static final int MAX_ROUNDS = 3;

    private static final byte AKA_SUCCESS_TAG = (byte) 0xDB;
    private static final byte AKA_SYNC_FAILURE_TAG = (byte) 0xDC;

    /** Bootstrapped security associations, kept while the service process lives. */
    private static final SparseArray<Session> sSessions = new SparseArray<>();

    private final Context mContext;
    private final int mSubId;
    private final int mUiccAppType;
    private final TelephonyManager mTelephonyManager;

    static class GbaException extends Exception {
        private static final long serialVersionUID = 1L;

        final int reason;

        GbaException(int reason, String message) {
            this(reason, message, null);
        }

        GbaException(int reason, String message, Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }
    }

    static class NafKey {
        final byte[] ksNaf;
        final String btid;

        NafKey(byte[] ksNaf, String btid) {
            this.ksNaf = ksNaf;
            this.btid = btid;
        }
    }

    private static class Session {
        final String impi;
        final String btid;
        final byte[] ks;
        final byte[] rand;
        final Instant expiry;

        Session(String impi, String btid, byte[] ks, byte[] rand, Instant expiry) {
            this.impi = impi;
            this.btid = btid;
            this.ks = ks;
            this.rand = rand;
            this.expiry = expiry;
        }

        boolean isValid(String currentImpi) {
            return impi.equals(currentImpi) && expiry != null
                    && Instant.now().plusSeconds(60).isBefore(expiry);
        }
    }

    static class AkaResult {
        byte[] res;
        byte[] ck;
        byte[] ik;
        byte[] auts;
    }

    private static class HttpResult {
        int code;
        String wwwAuthenticate;
        String body;
    }

    GbaBootstrapper(Context context, int subId, int appType) {
        mContext = context;
        mSubId = subId;
        mUiccAppType = appType == TelephonyManager.APPTYPE_ISIM
                ? TelephonyManager.APPTYPE_ISIM : TelephonyManager.APPTYPE_USIM;
        mTelephonyManager = context.getSystemService(TelephonyManager.class)
                .createForSubscriptionId(subId);
    }

    NafKey getNafKey(String nafFqdn, byte[] uaSecurityProtocol, boolean forceBootStrapping)
            throws GbaException {
        String[] plmn = getPlmn();
        String impi = getImpi(plmn);

        Session session;
        synchronized (sSessions) {
            session = sSessions.get(mSubId);
        }
        if (forceBootStrapping || session == null || !session.isValid(impi)) {
            session = bootstrap(impi, plmn);
            synchronized (sSessions) {
                sSessions.put(mSubId, session);
            }
        } else {
            ImsLog.d(this, "reusing bootstrapped session btid=" + session.btid);
        }

        byte[] nafId = concat(nafFqdn.getBytes(StandardCharsets.UTF_8), uaSecurityProtocol);
        byte[] ksNaf = kdf(session.ks, (byte) 0x01,
                "gba-me".getBytes(StandardCharsets.UTF_8),
                session.rand,
                session.impi.getBytes(StandardCharsets.UTF_8),
                nafId);
        return new NafKey(ksNaf, session.btid);
    }

    private String[] getPlmn() throws GbaException {
        String simOperator = mTelephonyManager.getSimOperator();
        if (TextUtils.isEmpty(simOperator) || simOperator.length() < 5) {
            throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_FEATURE_NOT_READY,
                    "SIM operator unavailable");
        }
        String mcc = simOperator.substring(0, 3);
        String mnc = simOperator.substring(3);
        if (mnc.length() == 2) {
            mnc = "0" + mnc;
        }
        return new String[] { mcc, mnc };
    }

    /** Private user identity derived from the IMSI, 3GPP TS 23.003 section 13.3. */
    private String getImpi(String[] plmn) throws GbaException {
        String imsi = mTelephonyManager.getSubscriberId();
        if (TextUtils.isEmpty(imsi)) {
            throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_FEATURE_NOT_READY,
                    "IMSI unavailable");
        }
        return imsi + "@ims.mnc" + plmn[1] + ".mcc" + plmn[0] + ".3gppnetwork.org";
    }

    /** BSF address, 3GPP TS 23.003 section 16.2. */
    private static String getBsfUrl(String[] plmn) {
        return "http://bsf.mnc" + plmn[1] + ".mcc" + plmn[0] + ".pub.3gppnetwork.org/";
    }

    private Session bootstrap(String impi, String[] plmn) throws GbaException {
        String bsfUrl = getBsfUrl(plmn);
        URL url;
        try {
            url = URI.create(bsfUrl).toURL();
        } catch (IllegalArgumentException | IOException e) {
            throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_FEATURE_NOT_SUPPORTED,
                    "invalid BSF URL " + bsfUrl, e);
        }
        String uri = TextUtils.isEmpty(url.getPath()) ? "/" : url.getPath();
        ImsLog.d(this, "bootstrapping with " + bsfUrl);

        NetworkHolder holder = acquireNetwork();
        try {
            String authorization = "Digest username=\"" + impi + "\", realm=\"" + url.getHost()
                    + "\", nonce=\"\", uri=\"" + uri + "\", response=\"\"";

            for (int round = 0; round < MAX_ROUNDS; round++) {
                HttpResult result = get(holder.network, url, authorization);
                if (result.code != HttpURLConnection.HTTP_UNAUTHORIZED) {
                    throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_NETWORK_FAILURE,
                            "unexpected BSF response " + result.code + " to challenge request");
                }

                Map<String, String> challenge = parseDigestChallenge(result.wwwAuthenticate);
                String nonce = challenge.get("nonce");
                String realm = challenge.get("realm");
                if (nonce == null || realm == null) {
                    throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_NETWORK_FAILURE,
                            "malformed challenge: " + result.wwwAuthenticate);
                }
                byte[] nonceBytes = Base64.decode(nonce, Base64.DEFAULT);
                if (nonceBytes.length < 32) {
                    throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_NETWORK_FAILURE,
                            "AKA nonce too short");
                }
                byte[] rand = slice(nonceBytes, 0, 16);
                byte[] autn = slice(nonceBytes, 16, 16);

                AkaResult aka = runAka(rand, autn);
                byte[] password = aka.auts != null ? new byte[0] : aka.res;
                String response = buildAuthorization(impi, realm, nonce, uri, challenge,
                        password, aka.auts);

                result = get(holder.network, url, response);
                if (aka.auts != null) {
                    // The BSF answers a resynchronisation with a fresh challenge.
                    ImsLog.w(this, "AKA sequence resynchronisation, round " + round);
                    if (result.code != HttpURLConnection.HTTP_UNAUTHORIZED) {
                        throw new GbaException(
                                TelephonyManager.GBA_FAILURE_REASON_NETWORK_FAILURE,
                                "unexpected BSF response " + result.code + " to resync");
                    }
                    continue;
                }
                if (result.code != HttpURLConnection.HTTP_OK) {
                    throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_NETWORK_FAILURE,
                            "BSF rejected authentication: " + result.code);
                }

                String btid = xmlValue(result.body, "btid");
                if (TextUtils.isEmpty(btid)) {
                    throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_NETWORK_FAILURE,
                            "no B-TID in BSF response");
                }
                Instant expiry = parseLifetime(xmlValue(result.body, "lifetime"));
                ImsLog.d(this, "bootstrapped btid=" + btid + " lifetime=" + expiry);
                return new Session(impi, btid, concat(aka.ck, aka.ik), rand, expiry);
            }
            throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_NETWORK_FAILURE,
                    "too many authentication rounds");
        } finally {
            holder.release();
        }
    }

    private AkaResult runAka(byte[] rand, byte[] autn) throws GbaException {
        byte[] challenge = new byte[2 + rand.length + autn.length];
        challenge[0] = (byte) rand.length;
        System.arraycopy(rand, 0, challenge, 1, rand.length);
        challenge[1 + rand.length] = (byte) autn.length;
        System.arraycopy(autn, 0, challenge, 2 + rand.length, autn.length);

        String response = mTelephonyManager.getIccAuthentication(mUiccAppType,
                TelephonyManager.AUTHTYPE_EAP_AKA,
                Base64.encodeToString(challenge, Base64.NO_WRAP));
        if (TextUtils.isEmpty(response)) {
            throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_UNKNOWN,
                    "SIM authentication failed (MAC failure or SIM error)");
        }
        return parseAkaResponse(Base64.decode(response, Base64.DEFAULT));
    }

    static AkaResult parseAkaResponse(byte[] data) throws GbaException {
        try {
            AkaResult result = new AkaResult();
            int pos = 1;
            if (data[0] == AKA_SUCCESS_TAG) {
                int len = data[pos++] & 0xff;
                result.res = slice(data, pos, len);
                pos += len;
                len = data[pos++] & 0xff;
                result.ck = slice(data, pos, len);
                pos += len;
                len = data[pos++] & 0xff;
                result.ik = slice(data, pos, len);
                if (result.ck.length != 16 || result.ik.length != 16) {
                    throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_UNKNOWN,
                            "invalid CK/IK length");
                }
                return result;
            } else if (data[0] == AKA_SYNC_FAILURE_TAG) {
                int len = data[pos++] & 0xff;
                result.auts = slice(data, pos, len);
                return result;
            }
        } catch (ArrayIndexOutOfBoundsException e) {
            throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_UNKNOWN,
                    "truncated SIM authentication response", e);
        }
        throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_UNKNOWN,
                "unknown SIM authentication response tag " + (data[0] & 0xff));
    }

    /** RFC 3310 / RFC 2617 digest response using RES (or an empty password on resync). */
    static String buildAuthorization(String username, String realm, String nonce, String uri,
            Map<String, String> challenge, byte[] password, byte[] auts) throws GbaException {
        byte[] cnonce = new byte[16];
        new SecureRandom().nextBytes(cnonce);
        return buildAuthorization(username, realm, nonce, uri, challenge, password, auts,
                toHex(cnonce));
    }

    static String buildAuthorization(String username, String realm, String nonce, String uri,
            Map<String, String> challenge, byte[] password, byte[] auts, String cnonce)
            throws GbaException {
        String qops = challenge.get("qop");
        String qop = null;
        if (qops != null) {
            for (String q : qops.split(",")) {
                q = q.trim();
                if (q.equals("auth-int")) {
                    qop = q;
                    break;
                } else if (q.equals("auth")) {
                    qop = q;
                }
            }
        }

        String ha1 = md5Hex(concat((username + ":" + realm + ":")
                .getBytes(StandardCharsets.UTF_8), password));
        String a2 = "GET:" + uri;
        if ("auth-int".equals(qop)) {
            a2 += ":" + md5Hex(new byte[0]);
        }
        String ha2 = md5Hex(a2.getBytes(StandardCharsets.UTF_8));

        String nc = "00000001";
        String digest;
        if (qop != null) {
            digest = md5Hex((ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":" + qop + ":" + ha2)
                    .getBytes(StandardCharsets.UTF_8));
        } else {
            digest = md5Hex((ha1 + ":" + nonce + ":" + ha2).getBytes(StandardCharsets.UTF_8));
        }

        StringBuilder sb = new StringBuilder("Digest username=\"").append(username)
                .append("\", realm=\"").append(realm)
                .append("\", nonce=\"").append(nonce)
                .append("\", uri=\"").append(uri).append('"');
        if (qop != null) {
            sb.append(", qop=").append(qop)
                    .append(", nc=").append(nc)
                    .append(", cnonce=\"").append(cnonce).append('"');
        }
        sb.append(", response=\"").append(digest).append('"');
        String opaque = challenge.get("opaque");
        if (opaque != null) {
            sb.append(", opaque=\"").append(opaque).append('"');
        }
        String algorithm = challenge.get("algorithm");
        if (algorithm != null) {
            sb.append(", algorithm=").append(algorithm);
        }
        if (auts != null) {
            sb.append(", auts=\"").append(Base64.encodeToString(auts, Base64.NO_WRAP))
                    .append('"');
        }
        return sb.toString();
    }

    static Map<String, String> parseDigestChallenge(String header) throws GbaException {
        if (header == null || !header.regionMatches(true, 0, "Digest", 0, 6)) {
            throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_NETWORK_FAILURE,
                    "no digest challenge from BSF: " + header);
        }
        Map<String, String> params = new HashMap<>();
        Matcher m = Pattern.compile("([A-Za-z0-9_-]+)\\s*=\\s*(?:\"((?:[^\"\\\\]|\\\\.)*)\"|([^,\\s]*))")
                .matcher(header.substring(6));
        while (m.find()) {
            String value = m.group(2) != null ? m.group(2) : m.group(3);
            params.put(m.group(1).toLowerCase(), value);
        }
        return params;
    }

    /** KDF from 3GPP TS 33.220 Annex B.2: HMAC-SHA-256(Key, FC || P0 || L0 || ... ). */
    static byte[] kdf(byte[] key, byte fc, byte[]... params) throws GbaException {
        ByteArrayOutputStream s = new ByteArrayOutputStream();
        s.write(fc);
        for (byte[] p : params) {
            s.write(p, 0, p.length);
            s.write((p.length >> 8) & 0xff);
            s.write(p.length & 0xff);
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(s.toByteArray());
        } catch (GeneralSecurityException e) {
            throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_UNKNOWN,
                    "HMAC-SHA256 unavailable", e);
        }
    }

    private HttpResult get(Network network, URL url, String authorization)
            throws GbaException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) (network != null
                    ? network.openConnection(url) : url.openConnection());
            conn.setConnectTimeout(HTTP_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "Android 3gpp-gba");
            conn.setRequestProperty("Authorization", authorization);

            HttpResult result = new HttpResult();
            result.code = conn.getResponseCode();
            Map<String, List<String>> headers = conn.getHeaderFields();
            for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                if ("WWW-Authenticate".equalsIgnoreCase(e.getKey())) {
                    for (String v : e.getValue()) {
                        if (v.regionMatches(true, 0, "Digest", 0, 6)) {
                            result.wwwAuthenticate = v;
                        }
                    }
                }
            }
            InputStream in = result.code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            result.body = in != null ? readAll(in) : "";
            ImsLog.d(this, "BSF HTTP " + result.code);
            return result;
        } catch (IOException e) {
            throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_NETWORK_FAILURE,
                    "BSF request failed: " + e, e);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private class NetworkHolder {
        Network network;
        ConnectivityManager.NetworkCallback callback;

        void release() {
            if (callback != null) {
                mContext.getSystemService(ConnectivityManager.class)
                        .unregisterNetworkCallback(callback);
            }
        }
    }

    /**
     * Uses the XCAP PDN, which the IMS stack keeps up while it is waiting for keys, and falls
     * back to the default network.
     */
    private NetworkHolder acquireNetwork() {
        ConnectivityManager cm = mContext.getSystemService(ConnectivityManager.class);
        NetworkHolder holder = new NetworkHolder();
        CompletableFuture<Network> future = new CompletableFuture<>();
        holder.callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                future.complete(network);
            }
        };
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_XCAP)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .setNetworkSpecifier(new TelephonyNetworkSpecifier.Builder()
                        .setSubscriptionId(mSubId).build())
                .build();
        try {
            cm.requestNetwork(request, holder.callback);
            holder.network = future.get(NETWORK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            ImsLog.d(this, "using XCAP network " + holder.network);
        } catch (Exception e) {
            ImsLog.w(this, "XCAP network unavailable, using default network: " + e);
            holder.network = cm.getActiveNetwork();
        }
        return holder;
    }

    private Instant parseLifetime(String lifetime) {
        if (TextUtils.isEmpty(lifetime)) {
            return null;
        }
        try {
            return OffsetDateTime.parse(lifetime.trim()).toInstant();
        } catch (RuntimeException e) {
            ImsLog.w(this, "unparsable lifetime " + lifetime);
            return null;
        }
    }

    private static String xmlValue(String xml, String tag) {
        if (xml == null) {
            return null;
        }
        Matcher m = Pattern.compile("<(?:\\w+:)?" + tag + "\\b[^>]*>([^<]*)</").matcher(xml);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toString("UTF-8");
    }

    private static String md5Hex(byte[] data) throws GbaException {
        try {
            return toHex(MessageDigest.getInstance("MD5").digest(data));
        } catch (GeneralSecurityException e) {
            throw new GbaException(TelephonyManager.GBA_FAILURE_REASON_UNKNOWN,
                    "MD5 unavailable", e);
        }
    }

    private static String toHex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16))
                    .append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }

    private static byte[] slice(byte[] data, int offset, int length) {
        if (offset + length > data.length) {
            throw new ArrayIndexOutOfBoundsException(offset + length);
        }
        byte[] out = new byte[length];
        System.arraycopy(data, offset, out, 0, length);
        return out;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}

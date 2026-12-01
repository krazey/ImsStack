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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

@RunWith(JUnit4.class)
public class GbaBootstrapperTest {

    @Test
    public void testParseDigestChallenge() throws Exception {
        Map<String, String> params = GbaBootstrapper.parseDigestChallenge(
                "Digest realm=\"bsf.example.org\", nonce=\"AAAA/w==\", algorithm=AKAv1-MD5, "
                        + "qop=\"auth,auth-int\", opaque=\"5ccc\"");

        assertEquals("bsf.example.org", params.get("realm"));
        assertEquals("AAAA/w==", params.get("nonce"));
        assertEquals("AKAv1-MD5", params.get("algorithm"));
        assertEquals("auth,auth-int", params.get("qop"));
        assertEquals("5ccc", params.get("opaque"));
    }

    @Test
    public void testParseDigestChallenge_notDigest() {
        try {
            GbaBootstrapper.parseDigestChallenge("Basic realm=\"x\"");
            fail();
        } catch (GbaBootstrapper.GbaException expected) {
        }
    }

    /** RFC 2617 section 3.5 example. */
    @Test
    public void testBuildAuthorization_rfc2617() throws Exception {
        Map<String, String> challenge = new HashMap<>();
        challenge.put("qop", "auth");
        challenge.put("opaque", "5ccc069c403ebaf9f0171e9517f40e41");

        String authorization = GbaBootstrapper.buildAuthorization("Mufasa",
                "testrealm@host.com", "dcd98b7102dd2f0e8b11d0f600bfb0c093", "/dir/index.html",
                challenge, "Circle Of Life".getBytes(StandardCharsets.UTF_8), null, "0a4f113b");

        assertTrue(authorization, authorization.contains(
                "response=\"6629fae49393a05397450978507c4ef1\""));
        assertTrue(authorization, authorization.contains("qop=auth, nc=00000001"));
        assertTrue(authorization, authorization.contains(
                "opaque=\"5ccc069c403ebaf9f0171e9517f40e41\""));
    }

    @Test
    public void testParseAkaResponse_success() throws Exception {
        byte[] res = bytes(8, 0x11);
        byte[] ck = bytes(16, 0x22);
        byte[] ik = bytes(16, 0x33);
        byte[] data = concat(new byte[] { (byte) 0xDB, 8 }, res, new byte[] { 16 }, ck,
                new byte[] { 16 }, ik);

        GbaBootstrapper.AkaResult result = GbaBootstrapper.parseAkaResponse(data);

        assertArrayEquals(res, result.res);
        assertArrayEquals(ck, result.ck);
        assertArrayEquals(ik, result.ik);
        assertNull(result.auts);
    }

    @Test
    public void testParseAkaResponse_syncFailure() throws Exception {
        byte[] auts = bytes(14, 0x44);

        GbaBootstrapper.AkaResult result = GbaBootstrapper.parseAkaResponse(
                concat(new byte[] { (byte) 0xDC, 14 }, auts));

        assertArrayEquals(auts, result.auts);
        assertNull(result.res);
    }

    @Test
    public void testParseAkaResponse_truncated() {
        try {
            GbaBootstrapper.parseAkaResponse(new byte[] { (byte) 0xDB, 8, 1, 2 });
            fail();
        } catch (GbaBootstrapper.GbaException expected) {
        }
    }

    /** Ks_NAF = KDF(Ks, "gba-me", RAND, IMPI, NAF_Id), 3GPP TS 33.220 Annex B. */
    @Test
    public void testKdfKsNaf() throws Exception {
        byte[] ks = new byte[32];
        for (int i = 0; i < ks.length; i++) {
            ks[i] = (byte) i;
        }
        byte[] nafId = concat(
                "xcap.ims.mnc001.mcc001.pub.3gppnetwork.org".getBytes(StandardCharsets.UTF_8),
                new byte[] { 0x01, 0x00, 0x00, 0x00, 0x02 });

        byte[] ksNaf = GbaBootstrapper.kdf(ks, (byte) 0x01,
                "gba-me".getBytes(StandardCharsets.UTF_8),
                bytes(16, 0xa5),
                "001010123456789@ims.mnc001.mcc001.3gppnetwork.org"
                        .getBytes(StandardCharsets.UTF_8),
                nafId);

        assertEquals("5e086c97196f9a69f1039c481c80dee1cdd75ac96383c62511b12927ceec3518",
                hex(ksNaf));
    }

    private static byte[] bytes(int length, int value) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] p : parts) {
            length += p.length;
        }
        byte[] out = new byte[length];
        int pos = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, pos, p.length);
            pos += p.length;
        }
        return out;
    }

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16))
                    .append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }
}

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

import android.net.Uri;
import android.telephony.TelephonyManager;
import android.telephony.gba.GbaService;
import android.text.TextUtils;

import com.android.imsstack.util.ImsLog;

/**
 * GBA_ME (3GPP TS 33.220) bootstrapping service.
 *
 * Telephony binds to this service, selected by its config_gba_package, when
 * {@link TelephonyManager#bootstrapAuthenticationRequest} is called. The SSC enabler uses it
 * through {@link com.android.imsstack.core.agents.GbaAgent} to obtain Ks_NAF and B-TID for
 * XCAP (Ut) supplementary service requests.
 */
public class ImsGbaService extends GbaService {
    private static final String GBA_ME_PREFIX = "3GPP-bootstrapping";

    @Override
    public void onAuthenticationRequest(int subscriptionId, int token, int appType,
            Uri nafUrl, byte[] securityProtocol, boolean forceBootStrapping) {
        String nafFqdn = nafUrl != null ? nafUrl.getHost() : null;
        String mode = nafUrl != null ? nafUrl.getUserInfo() : null;
        ImsLog.d(this, "request token=" + token + " sub=" + subscriptionId + " appType="
                + appType + " mode=" + mode + " naf=" + nafFqdn + " force=" + forceBootStrapping);

        if (TextUtils.isEmpty(nafFqdn) || securityProtocol == null) {
            reportAuthenticationFailure(token,
                    TelephonyManager.GBA_FAILURE_REASON_INCORRECT_NAF_ID);
            return;
        }
        if (!TextUtils.isEmpty(mode) && !GBA_ME_PREFIX.equalsIgnoreCase(mode)) {
            // GBA_U and GBA_Digest are not implemented.
            ImsLog.w(this, "unsupported GBA mode " + mode);
            reportAuthenticationFailure(token,
                    TelephonyManager.GBA_FAILURE_REASON_FEATURE_NOT_SUPPORTED);
            return;
        }

        try {
            GbaBootstrapper.NafKey key = new GbaBootstrapper(this, subscriptionId, appType)
                    .getNafKey(nafFqdn, securityProtocol, forceBootStrapping);
            ImsLog.d(this, "keys available token=" + token + " btid=" + key.btid);
            reportKeysAvailable(token, key.ksNaf, key.btid);
        } catch (GbaBootstrapper.GbaException e) {
            ImsLog.e(this, "bootstrapping failed: " + e.getMessage(), e.getCause());
            reportAuthenticationFailure(token, e.reason);
        } catch (RuntimeException e) {
            ImsLog.e(this, "bootstrapping failed", e);
            reportAuthenticationFailure(token, TelephonyManager.GBA_FAILURE_REASON_UNKNOWN);
        }
    }
}

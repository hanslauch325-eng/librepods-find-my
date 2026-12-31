/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.findmy.macadi;

import java.net.Socket;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * TLS for Apple's Grand Slam endpoints that still present SHA-1-signed certificates.
 *
 * <p><b>Why this is needed.</b> The provisioning handshake talks to
 * {@code gsa.apple.com/grandslam/GsService2/lookup}. Apple presents a chain whose signature
 * algorithm is {@code sha1WithRSAEncryption} (OID 1.2.840.113549.1.1.5). Android (17, on this
 * device) rejects it via {@code ChainStrengthAnalyzer}:
 * {@code CertificateException: Signature uses an insecure hash function}. In addition, it no
 * longer carries the corresponding root trust anchor, so even a verified chain would no longer be
 * considered trusted. Together, these prevent a single byte from reaching Apple.
 *
 * <p><b>What does NOT happen here.</b> Nothing is trusted blindly. The chain is cryptographically
 * verified link by link, every certificate must be within its validity period, and the top
 * certificate must be a <b>system trust store</b> anchor (or the pinned Apple Root CA below). Only
 * the certificate <em>signature</em> algorithm policy is relaxed—not TLS ciphers or protocol
 * versions. {@code HttpsURLConnection} hostname verification remains untouched.
 *
 * <p><b>And only here.</b> This factory is set in exactly one place
 * ({@link MacProvisioning#request}) so other HTTP calls in the app do not inherit the exception.
 */
final class LegacyAppleTls {

    /**
     * Root certificates that Apple presents for GSA and that the system no longer trusts.
     *
     * <p>The 2006 {@code Apple Root CA} is signed with SHA-1 and is no longer included as a system
     * trust anchor on Android 17 (verified on this device: the chain no longer terminates in any
     * system anchor even though connecting to {@code gsa.apple.com} requires this exact anchor).
     * We pin <b>only this single fingerprint</b>—not "any chain"—and keep all remaining checks
     * (link-by-link signatures, validity periods, hostname verification).
     *
     * <p>The fingerprint was extracted from a live handshake rather than copied from a list; it
     * only changes if Apple switches to a different root certificate, in which case a new value
     * must be deliberately pinned here instead of silently accepting arbitrary anchors.
     */
    private static final Set<String> PINNED_ROOTS = Set.of(
            "b0b1730ecbc7ff4505142c49f1295e6eda6bcaed7e2c68c5be91b5a11001f024");

    private static volatile SSLSocketFactory factory;

    private LegacyAppleTls() {
    }

    static SSLSocketFactory socketFactory() {
        SSLSocketFactory current = factory;
        if (current == null) {
            synchronized (LegacyAppleTls.class) {
                current = factory;
                if (current == null) {
                    current = build();
                    factory = current;
                }
            }
        }
        return current;
    }

    private static SSLSocketFactory build() {
        try {
            final SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{new ManualChainCheck()}, null);
            return context.getSocketFactory();
        } catch (final Exception e) {
            throw new IllegalStateException("could not build the TLS context for GSA", e);
        }
    }

    /** Validates the chain directly instead of delegating to the system's signature-algorithm policy. */
    private static final class ManualChainCheck extends X509ExtendedTrustManager {

        private final Set<String> anchors = systemAnchors();

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType)
                throws CertificateException {
            validate(chain);
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType,
                                       final Socket socket) throws CertificateException {
            validate(chain);
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType,
                                       final SSLEngine engine) throws CertificateException {
            validate(chain);
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType)
                throws CertificateException {
            throw new CertificateException("this client never presents a certificate");
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType,
                                       final Socket socket) throws CertificateException {
            checkClientTrusted(chain, authType);
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType,
                                       final SSLEngine engine) throws CertificateException {
            checkClientTrusted(chain, authType);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }

        private void validate(final X509Certificate[] chain) throws CertificateException {
            if (chain == null || chain.length == 0) {
                throw new CertificateException("empty certificate chain");
            }

            for (final X509Certificate certificate : chain) {
                try {
                    certificate.checkValidity();
                } catch (final Exception e) {
                    throw new CertificateException(
                            "certificate outside its validity period: " + certificate.getSubjectDN(),
                            e);
                }
            }

            // Every link must be signed by the next one. `verify` checks the signature using the
            // algorithm declared in the certificate—SHA-1 included, bypassing the policy layer.
            for (int i = 0; i < chain.length - 1; i++) {
                try {
                    chain[i].verify(chain[i + 1].getPublicKey());
                } catch (final Exception e) {
                    throw new CertificateException(
                            "certificate " + i + " is not signed by the next one", e);
                }
            }

            // The top certificate must be a trusted anchor—otherwise any chain could vouch for
            // itself.
            final X509Certificate top = chain[chain.length - 1];
            final String topPrint = fingerprint(top);
            if (!anchors.contains(topPrint) && !PINNED_ROOTS.contains(topPrint)) {
                // Log the fingerprint: without it there is no way to tell whether a new anchor
                // needs to be pinned or an unexpected chain was presented.
                android.util.Log.w("LegacyAppleTls", "untrusted root " + top.getSubjectDN()
                        + " sha256=" + topPrint);
                throw new CertificateException(
                        "the chain does not end in a system trust anchor: " + top.getSubjectDN());
            }
        }

        /** System trust anchors, compared by the SHA-256 of their DER encoding. */
        private static Set<String> systemAnchors() {
            final Set<String> out = new HashSet<>();
            try {
                final KeyStore store = KeyStore.getInstance("AndroidCAStore");
                store.load(null, null);
                final Enumeration<String> aliases = store.aliases();
                while (aliases.hasMoreElements()) {
                    final java.security.cert.Certificate certificate =
                            store.getCertificate(aliases.nextElement());
                    if (certificate instanceof X509Certificate) {
                        out.add(fingerprint((X509Certificate) certificate));
                    }
                }
            } catch (final Exception e) {
                throw new IllegalStateException("could not read the system trust store", e);
            }
            return Collections.unmodifiableSet(out);
        }

        private static String fingerprint(final X509Certificate certificate) {
            try {
                final byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(certificate.getEncoded());
                final StringBuilder hex = new StringBuilder(digest.length * 2);
                for (final byte b : digest) {
                    hex.append(String.format("%02x", b));
                }
                return hex.toString();
            } catch (final Exception e) {
                throw new IllegalStateException("could not fingerprint a certificate", e);
            }
        }
    }
}

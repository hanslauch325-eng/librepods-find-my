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

package me.kavishdevar.librepods.findmy;

/**
 * Source of Anisette headers as required by Python.
 *
 * <p>The integration seam for {@code :macadi}: Python calls this method synchronously while
 * executing on a background thread. Normally served by the emulated Mac, though a test
 * implementation can return fixed headers.
 */
public interface AnisetteHeaders {

    /**
     * Identity of the machine generating the headers, as JSON or {@code null}.
     *
     * <p><b>Why this goes beyond the headers.</b> The login client (FindMy.py) populates client
     * info, User-Agent, and serial number from its own {@code DeviceIdentity}, not from the
     * header map. If left at its defaults, the login claims a <em>different</em> machine than the
     * one whose OTP is in the headers, and Apple rejects sign-in at the first step before even
     * checking the password.
     *
     * <p>Expected fields: {@code serial}, {@code model}, {@code osName}, {@code osVersion},
     * {@code osBuild}, {@code cfnetwork}, {@code darwin}.
     */
    default String identityJson() {
        return null;
    }


    /**
     * @param withClientInfo whether {@code X-MMe-Client-Info} is expected in addition
     * @param serial         desired {@code X-Apple-I-SRL-NO}, or empty if unspecified
     * @return JSON object mapping header names to header values
     */
    String headersJson(boolean withClientInfo, String serial);
}

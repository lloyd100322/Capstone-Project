const crypto = require("crypto");
const { onSchedule } = require("firebase-functions/v2/scheduler");
const INVITE_TTL_MS = 7 * 86400000;
const LOCATION_TTL_MS = 30 * 86400000;
const LOCATION_MAX_AGE_MS = 15 * 60000;
const REQUEST_ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;

function normalizePhone(value) {
  const raw = String(value || "").trim();
  const digits = raw.replace(/[^\d]/g, "");
  if (/^\+639\d{9}$/.test(raw)) return raw;
  if (/^639\d{9}$/.test(digits)) return "+" + digits;
  if (/^09\d{9}$/.test(digits)) return "+63" + digits.slice(1);
  if (/^9\d{9}$/.test(digits)) return "+63" + digits;
  return "";
}
function invitationId(phone) {
  return crypto.createHash("sha256").update(phone).digest("hex");
}
function writeAudit(tx, db, FieldValue, actor, action, detail, suffix) {
  const id = "server_" + action.toLowerCase().replace(/[^a-z0-9]+/g, "_") + "_" + suffix;
  tx.create(db.collection("activityLogs").doc(id), {
    actorId: actor.user.get("userId") || actor.phone,
    actorName: [actor.user.get("firstName"), actor.user.get("lastName")]
      .filter((v) => typeof v === "string" && v.trim()).join(" ").trim(),
    actorRole: actor.role, actorPhone: actor.phone, action,
    detail: String(detail || "").slice(0, 300),
    createdAt: FieldValue.serverTimestamp(),
  });
}
function hasRecentPhoneAuth(request) {
  const phone = request.auth && request.auth.token.phone_number;
  const claims = request.auth && request.auth.token.firebase;
  const authTime = Number(request.auth && request.auth.token.auth_time);
  const now = Math.floor(Date.now() / 1000);
  return typeof phone === "string" && /^\+639\d{9}$/.test(phone) &&
    claims && claims.sign_in_provider === "phone" &&
    Number.isSafeInteger(authTime) && authTime > 0 &&
    authTime <= now + 60 && now - authTime <= 600;
}

module.exports = ({ db, FieldValue, HttpsError, onCall, getVerifiedUserContext,
  sendUserNotificationPush, isQueueActive }) => {
  const functions = {};

  functions.createSuperadminInvite = onCall(
    { enforceAppCheck: true, region: "us-central1", maxInstances: 20 },
    async (request) => {
      const actor = await getVerifiedUserContext(request);
      if (actor.role !== "superadmin") {
        throw new HttpsError("permission-denied", "Only a Superadmin may create this invitation.");
      }
      const data = request.data || {};
      const phone = normalizePhone(data.phoneNumber);
      const firstName = typeof data.firstName === "string" ? data.firstName.trim() : "";
      const lastName = typeof data.lastName === "string" ? data.lastName.trim() : "";
      if (!phone || !firstName || !lastName || firstName.length > 80 || lastName.length > 80) {
        throw new HttpsError("invalid-argument", "Enter a valid Philippine phone number and name.");
      }
      const userRef = db.collection("users").doc(phone);
      const inviteRef = db.collection("superadminInvitations").doc(invitationId(phone));
      const expiresAt = new Date(Date.now() + INVITE_TTL_MS);
      await db.runTransaction(async (tx) => {
        const [user, invite] = await Promise.all([tx.get(userRef), tx.get(inviteRef)]);
        if (user.exists) throw new HttpsError("already-exists", "An account already exists for this number.");
        const oldExpiry = invite.get("expiresAt");
        const oldMs = oldExpiry && typeof oldExpiry.toMillis === "function"
          ? oldExpiry.toMillis() : oldExpiry instanceof Date ? oldExpiry.getTime() : 0;
        if (invite.get("status") === "pending" && oldMs > Date.now()) {
          throw new HttpsError("already-exists", "An active invitation already exists for this number.");
        }
        tx.set(inviteRef, {
          phoneNumber: phone, firstName, lastName, role: "superadmin", status: "pending",
          invitedByPhone: actor.phone, invitedByUserId: actor.user.get("userId") || "",
          createdAt: FieldValue.serverTimestamp(), expiresAt,
        });
        writeAudit(tx, db, FieldValue, actor, "Superadmin Invite Created",
          "Invitation created for " + phone, crypto.randomBytes(8).toString("hex"));
      });
      return { success: true, expiresAt: expiresAt.toISOString() };
    }
  );

  functions.prepareSuperadminInviteOtp = onCall(
    { enforceAppCheck: true, region: "us-central1", maxInstances: 20 },
    async (request) => {
      const phone = normalizePhone(request.data && request.data.phoneNumber);
      if (!phone) {
        throw new HttpsError("invalid-argument", "Enter a valid Philippine phone number.");
      }
      const inviteRef = db.collection("superadminInvitations").doc(invitationId(phone));
      const limiterRef = db.collection("superadminInviteOtpRequests").doc(invitationId(phone));
      const now = Date.now();
      await db.runTransaction(async (tx) => {
        const [invite, limiter] = await Promise.all([
          tx.get(inviteRef), tx.get(limiterRef),
        ]);
        const expiry = invite.get("expiresAt");
        const expiryMs = expiry && typeof expiry.toMillis === "function"
          ? expiry.toMillis() : expiry instanceof Date ? expiry.getTime() : 0;
        if (!invite.exists || invite.get("phoneNumber") !== phone ||
            invite.get("status") !== "pending" || expiryMs <= now) {
          throw new HttpsError("failed-precondition", "No active invitation exists for this number.");
        }
        const last = limiter.get("lastRequestedAt");
        const lastMs = last && typeof last.toMillis === "function"
          ? last.toMillis() : last instanceof Date ? last.getTime() : 0;
        if (lastMs > now - 60000) {
          throw new HttpsError("resource-exhausted", "Wait one minute before requesting another verification code.");
        }
        tx.set(limiterRef, {
          lastRequestedAt: new Date(now),
          updatedAt: FieldValue.serverTimestamp(),
        });
      });
      return { ready: true };
    }
  );

  functions.claimSuperadminInvite = onCall(
    { enforceAppCheck: true, region: "us-central1", maxInstances: 20 },
    async (request) => {
      if (!request.auth) throw new HttpsError("unauthenticated", "Verify the phone with OTP first.");
      if (!hasRecentPhoneAuth(request)) {
        throw new HttpsError("permission-denied", "The phone verification expired or is invalid.");
      }
      const phone = request.auth.token.phone_number;
      const password = request.data && request.data.password;
      if (typeof password !== "string" || password.length < 6 || password.length > 128) {
        throw new HttpsError("invalid-argument", "Password must contain 6 to 128 characters.");
      }
      const inviteRef = db.collection("superadminInvitations").doc(invitationId(phone));
      const userRef = db.collection("users").doc(phone);
      const secretRef = db.collection("userSecrets").doc(phone);
      const salt = crypto.randomBytes(16).toString("hex");
      const hash = crypto.pbkdf2Sync(password, Buffer.from(salt, "hex"), 210000, 32, "sha256").toString("hex");
      const userId = crypto.randomBytes(16).toString("hex");
      await db.runTransaction(async (tx) => {
        const [invite, user, secret] = await Promise.all([
          tx.get(inviteRef), tx.get(userRef), tx.get(secretRef),
        ]);
        const expiry = invite.get("expiresAt");
        const expiryMs = expiry && typeof expiry.toMillis === "function"
          ? expiry.toMillis() : expiry instanceof Date ? expiry.getTime() : 0;
        if (!invite.exists || invite.get("phoneNumber") !== phone ||
            invite.get("status") !== "pending" || expiryMs <= Date.now()) {
          throw new HttpsError("failed-precondition", "No active invitation exists for this number.");
        }
        if (user.exists || secret.exists) {
          throw new HttpsError("already-exists", "An account already exists for this number.");
        }
        tx.create(userRef, {
          userId, firstName: invite.get("firstName"), lastName: invite.get("lastName"),
          phoneNumber: phone, role: "superadmin", status: "active",
          createdAt: FieldValue.serverTimestamp(),
        });
        tx.create(secretRef, {
          passwordHash: hash, passwordSalt: salt, iterations: 210000,
          createdAt: FieldValue.serverTimestamp(),
        });
        tx.update(inviteRef, {
          status: "claimed", claimedAt: FieldValue.serverTimestamp(), claimedByUid: request.auth.uid,
        });
        const profile = {
          get(field) {
            if (field === "userId") return userId;
            if (field === "firstName") return invite.get("firstName");
            if (field === "lastName") return invite.get("lastName");
            return null;
          },
        };
        writeAudit(tx, db, FieldValue, { phone, role: "superadmin", user: profile },
          "Superadmin Invite Claimed", "Superadmin account activated for " + phone,
          invitationId(phone).slice(0, 16));
      });
      return { success: true };
    }
  );

  functions.sendEmergencyAlert = onCall(
    { enforceAppCheck: true, region: "us-central1", maxInstances: 20 },
    async (request) => {
      const caller = await getVerifiedUserContext(request);
      if (caller.role !== "driver") {
        throw new HttpsError("permission-denied", "Only drivers may send an SOS.");
      }
      const data = request.data || {};
      const requestId = typeof data.requestId === "string" ? data.requestId : "";
      if (!REQUEST_ID.test(requestId)) throw new HttpsError("invalid-argument", "Invalid SOS request ID.");
      const lat = Number(data.latitude);
      const lon = Number(data.longitude);
      const accuracy = Number(data.accuracyMeters);
      const capturedAt = Number(data.capturedAtMillis);
      const manual = typeof data.manualLocation === "string" ? data.manualLocation.trim().slice(0, 200) : "";
      const hasGps = Number.isFinite(lat) && lat >= -90 && lat <= 90 &&
        Number.isFinite(lon) && lon >= -180 && lon <= 180;
      if (!hasGps && manual.length < 4) {
        throw new HttpsError("invalid-argument", "Provide GPS or a clear manual location.");
      }
      if (hasGps && (!Number.isSafeInteger(capturedAt) ||
          capturedAt > Date.now() + 60000 || Date.now() - capturedAt > 15 * 60000)) {
        throw new HttpsError("invalid-argument", "Location is stale. Capture it again.");
      }
      if (Number.isFinite(accuracy) && (accuracy < 0 || accuracy > 100000)) {
        throw new HttpsError("invalid-argument", "Invalid location accuracy.");
      }
      const driverId = String(caller.user.get("userId") || "");
      if (!driverId) throw new HttpsError("failed-precondition", "Could not verify the driver profile.");
      const alertId = "sos_" + request.auth.uid + "_" + requestId;
      const alertRef = db.collection("emergencyAlerts").doc(alertId);
      const name = [caller.user.get("firstName"), caller.user.get("lastName")]
        .filter((v) => typeof v === "string" && v.trim()).join(" ").trim() || "Driver";
      const plate = String(caller.user.get("plateNumber") || "").trim();
      const ownQueue = await db.collection("queue").where("driverId", "==", driverId).get();
      const activeEntry = ownQueue.docs.find((doc) => {
        const item = doc.data() || {};
        return isQueueActive(item) && item.isCancelled !== true;
      });
      const route = activeEntry ? String(activeEntry.get("route") || "").trim() : "";
      const peerIds = new Set([driverId]);
      if (route) {
        const routeQueue = await db.collection("queue").where("route", "==", route).get();
        routeQueue.docs.forEach((doc) => {
          const item = doc.data() || {};
          if (item.driverId && isQueueActive(item) && item.isCancelled !== true) peerIds.add(String(item.driverId));
        });
      }
      const allUsers = await db.collection("users").get();
      const recipients = allUsers.docs.filter((user) => {
        const role = String(user.get("role") || "").toLowerCase();
        const active = String(user.get("status") || "active").toLowerCase() === "active";
        if (!active || user.id === caller.phone || !user.get("userId")) return false;
        return role === "admin" || role === "superadmin" ||
          (role === "driver" && peerIds.has(String(user.get("userId"))));
      });
      const locationDescription = hasGps
        ? "GPS " + lat.toFixed(5) + ", " + lon.toFixed(5) +
          (Number.isFinite(accuracy) ? " (about " + Math.round(accuracy) + " m accuracy)" : "")
        : manual;
      const mapsUrl = hasGps ? "https://maps.google.com/?q=" + lat + "," + lon : "";
      const routeSuffix = route ? " • " + route : "";
      const body = (([name, plate].filter(Boolean).join(" • ") || "Driver") +
        " needs emergency help" + routeSuffix + ". Location: " + locationDescription).slice(0, 300);
      const visibleToUserIds = [driverId, ...recipients.map((u) => String(u.get("userId")))];

      const created = await db.runTransaction(async (tx) => {
        if ((await tx.get(alertRef)).exists) return false;
        tx.create(alertRef, {
          alertId, reportedBy: driverId, driverName: name, plateNumber: plate, route,
          visibleToUserIds, status: "open", locationType: hasGps ? "gps" : "manual",
          ...(hasGps ? {
            latitude: lat, longitude: lon, capturedAt: new Date(capturedAt),
            ...(Number.isFinite(accuracy) ? { accuracyMeters: accuracy } : {}),
            mapsUrl,
          } : {}),
          locationDescription,
          locationExpiresAt: new Date(Date.now() + LOCATION_TTL_MS),
          createdAt: FieldValue.serverTimestamp(),
        });
        writeAudit(tx, db, FieldValue, caller, "Driver SOS Sent",
          "Emergency alert " + alertId, requestId);
        return true;
      });

      // Keep the alert and authoritative audit record atomic, while writing
      // recipient notifications in bounded batches. A retry uses stable IDs
      // and create-only writes, so it cannot reset a responder's read state.
      const notificationWrites = recipients.map((user) => ({
        user,
        ref: user.ref.collection("notifications").doc("emergency_" + alertId),
        data: {
          type: "emergency", title: "Driver SOS", body, entityId: alertId,
          driverId, driverName: name, plateNumber: plate, route,
          locationType: hasGps ? "gps" : "manual", locationDescription,
          ...(hasGps ? { latitude: lat, longitude: lon, accuracyMeters: accuracy, mapsUrl } : {}),
          read: false, createdAt: FieldValue.serverTimestamp(),
        },
      }));
      for (let index = 0; index < notificationWrites.length; index += 450) {
        const chunk = notificationWrites.slice(index, index + 450);
        const snapshots = await db.getAll(...chunk.map((write) => write.ref));
        const missing = chunk.filter((write, offset) => !snapshots[offset].exists);
        if (missing.length > 0) {
          const batch = db.batch();
          missing.forEach((write) => batch.create(write.ref, write.data));
          try {
            await batch.commit();
          } catch (error) {
            // Concurrent duplicate requests can race between the existence
            // reads and create batch. Accept only if the competing request
            // created every same deterministic notification.
            const afterRace = await db.getAll(...missing.map((write) => write.ref));
            if (afterRace.some((snapshot) => !snapshot.exists)) throw error;
          }
        }
      }

      // Keep precise coordinates in the authenticated in-app notification.
      // Push previews can be visible on a lock screen, so they disclose no GPS.
      const pushBody = "A driver requested emergency help. Open EnerJeep to view the shared location.";
      await Promise.all(recipients.map((user) => sendUserNotificationPush(
        user, "Driver SOS", pushBody, { type: "emergency", alertId }, "enerjeep_incident"
      )));
      return { success: true, alertId, duplicate: !created };
    }
  );

  functions.expireEmergencyLocationData = onSchedule(
    { schedule: "every day 02:00", timeZone: "Asia/Manila", region: "us-central1" },
    async () => {
      const found = await db.collection("emergencyAlerts")
        .where("locationExpiresAt", "<=", new Date()).limit(100).get();
      for (const alert of found.docs.filter((doc) => doc.get("locationType") !== "expired")) {
        const notifications = await db.collectionGroup("notifications")
          .where("entityId", "==", alert.id).get();
        const matchingNotifications = notifications.docs.filter(
          (doc) => doc.get("type") === "emergency"
        );
        const chunks = [];
        for (let index = 0; index < matchingNotifications.length; index += 400) {
          chunks.push(matchingNotifications.slice(index, index + 400));
        }
        for (const chunk of chunks) {
          const batch = db.batch();
          chunk.forEach((doc) => batch.update(doc.ref, {
            latitude: FieldValue.delete(), longitude: FieldValue.delete(),
            accuracyMeters: FieldValue.delete(), mapsUrl: FieldValue.delete(),
            locationDescription: "Location details expired after 30 days.",
            body: "Driver SOS. Exact location details have expired.",
          }));
          await batch.commit();
        }
        // Keep the alert queryable until every recipient notification is scrubbed.
        await alert.ref.update({
          latitude: FieldValue.delete(), longitude: FieldValue.delete(),
          accuracyMeters: FieldValue.delete(), capturedAt: FieldValue.delete(),
          mapsUrl: FieldValue.delete(), locationExpiresAt: FieldValue.delete(),
          locationDescription: "Location details expired after 30 days.",
          locationType: "expired", locationExpiredAt: FieldValue.serverTimestamp(),
        });
      }
      return null;
    }
  );

  return functions;
};

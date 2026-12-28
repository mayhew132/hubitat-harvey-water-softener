/**
 *  Harvey i-Lid Water Softener
 *
 *  Reads a HarveyArc water softener (or another softener with an i-Lid) from the myHarvey
 *  cloud: salt level, days of salt remaining, whether the lid is on, the lid's batteries and
 *  its Wi-Fi strength.
 *
 *  A Groovy port of the Python library aioaquacell 1.0.0 by Jordi Epema
 *  (https://github.com/Jordi1990/aioaquacell), which Home Assistant's AquaCell integration
 *  uses. That library was reverse engineered from the official Android app, so this is not an
 *  official Harvey interface and could stop working if Harvey changes theirs.
 *
 *  Each check makes these calls, in this order:
 *    1. Sign in with Amazon Cognito. The password itself is never sent: the driver proves that
 *       it knows it (SRP). Later checks use the token from the last sign-in, which is kept in
 *       memory only, so the password is used again after a hub restart or when it expires.
 *    2. Swap the sign-in for temporary Amazon keys (GetId, then GetCredentialsForIdentity).
 *    3. Read the softener with a request signed with those keys (AWS Signature Version 4).
 *
 *  The lid sends new readings when it is lifted or put back, and otherwise only now and then.
 *  So a few checks a day are plenty for the salt, and frequent ones are for finding out sooner
 *  that the lid has been left off. healthStatus goes offline when the lid hasn't reported for
 *  three days, the same limit as Home Assistant: until then old readings can look fine.
 *
 *  1.0.0  27 Dec 2026  First version.
 *  1.0.1  27 Dec 2026  First public version. Adds the import address, and keeps the softener's
 *                      name (often a home address) and serial numbers out of the log.
 *  1.1.0  28 Dec 2026  Can check every 30 minutes or every hour. Keeps the last salt readings
 *                      while the lid is off, as it is the lid that measures the salt. When
 *                      someone has to put something right, such as a wrong password, scheduled
 *                      checks wait about 6 hours before trying again.
 *
 *  https://github.com/mayhew132/hubitat-harvey-water-softener
 *  Licensed under the Apache License 2.0, like the library it is ported from:
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.Field
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Field static final String VERSION = "1.1.0"

@Field static final String REGION = "eu-west-1"
@Field static final String API_HOST = "y7xyrocicl.execute-api.eu-west-1.amazonaws.com"
@Field static final String API_PATH = "/prod/v1/softeners/all"

// Each app has its own sign-in; the softener readings come from the same place.
@Field static final Map BRANDS = [
    harvey  : [app: "myHarvey", clientId: "67c9dtgnbjid8l9dh5juih2iq4", poolId: "eu-west-1_gtX9aUXzh",
               identityPoolId: "eu-west-1:f8177510-75ef-4533-a317-9ac8d240fcef"],
    aquacell: [app: "AquaCell", clientId: "64kp67l1jo9toeesan7s1sdpae", poolId: "eu-west-1_noZbcE2Av",
               identityPoolId: "eu-west-1:f44120d5-bd20-4461-b282-1ed637861951"]
]

// The fixed numbers Cognito uses for SRP: the 3072-bit group from RFC 5054, with generator 2.
@Field static final String SRP_N =
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1" +
    "29024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
    "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245" +
    "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
    "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D" +
    "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
    "83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
    "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
    "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9" +
    "DE2BCBF6955817183995497CEA956AE515D2261898FA0510" +
    "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64" +
    "ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
    "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6B" +
    "F12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
    "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB31" +
    "43DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF"
@Field static final String SRP_INFO = "Caldera Derived Key"

// Replies that mean the account or password needs attention, so trying again won't help.
@Field static final List REFUSED = ["NotAuthorizedException", "UserNotFoundException",
                                    "UserNotConfirmedException", "PasswordResetRequiredException"]

@Field static final List RETRY_MINUTES = [10, 30, 60]
// How long scheduled checks wait when trying again won't help. Under 6 hours, so that the
// check 6 hours later goes ahead.
@Field static final Long HOLD_MS = 5L * 3600 * 1000
@Field static final Long STALE_MS = 3L * 24 * 3600 * 1000

// The parts of a reply that go in the debug log. The rest can say who or where someone is.
@Field static final List LOGGED_KEYS = ["salt", "battery", "lidInPlace", "wifiLevel", "lastUpdate",
                                        "brand", "model", "fwVersion", "thresholds"]

// Sign-in tokens by device id. Memory only: not shown on the device page or kept in backups.
@Field static final Map SIGN_INS = new ConcurrentHashMap()

metadata {
    definition(name: "Harvey i-Lid Water Softener", namespace: "gmayhew", author: "Guy Mayhew",
               importUrl: "https://raw.githubusercontent.com/mayhew132/hubitat-harvey-water-softener/main/harvey-ilid-water-softener.groovy") {
        capability "Sensor"
        capability "Battery"                                      // the lid's batteries, %
        capability "Refresh"

        attribute "saltLevel", "NUMBER"                           // %, the lower of the two sides
        attribute "saltLeftSide", "NUMBER"                        // %
        attribute "saltRightSide", "NUMBER"                       // %
        attribute "saltDaysRemaining", "NUMBER"                   // days, for the softener as a whole
        attribute "saltLeftSideDays", "NUMBER"                    // days until this side runs out
        attribute "saltRightSideDays", "NUMBER"
        attribute "lidInPlace", "ENUM", ["yes", "no"]
        attribute "wifiStrength", "ENUM", ["high", "medium", "low"]
        attribute "healthStatus", "ENUM", ["online", "offline"]   // offline: no report for 3 days
        attribute "lastReport", "STRING"                          // when the lid last sent readings
        attribute "lastUpdated", "STRING"                         // last successful check
        attribute "updateStatus", "STRING"                        // OK, or what went wrong
    }
    preferences {
        input name: "brand", type: "enum", title: "App you use for the softener", options: [harvey: "myHarvey", aquacell: "AquaCell"], defaultValue: "harvey", required: true
        input name: "email", type: "text", title: "Email address you sign in to the app with", required: true
        input name: "password", type: "password", title: "Password for the app", description: "Stored on this hub and in its backups", required: true
        input name: "checkEvery", type: "enum", title: "How often to check", options: ["0": "Every 30 minutes", "1": "Every hour", "3": "Every 3 hours", "6": "Every 6 hours", "12": "Every 12 hours", "24": "Once a day"], defaultValue: "6"
        input name: "txtEnable", type: "bool", title: "Log changes", defaultValue: true
        input name: "logEnable", type: "bool", title: "Debug logging (turns itself off after 30 minutes)", defaultValue: false
    }
}

// ---------------------------------------------------------------- set-up and schedule

void installed() {
    log.info "${device.displayName}: installed (version ${VERSION})"
    initialize()
}

void updated() {
    log.info "${device.displayName}: preferences saved (version ${VERSION})"
    SIGN_INS.remove(deviceKey())
    initialize()
    if (logEnable) runIn(1800, "logsOff")
}

void uninstalled() {
    SIGN_INS.remove(deviceKey())
}

void initialize() {
    unschedule()
    state.retries = 0
    state.remove("holdUntil")
    String every = settings.checkEvery?.toString() ?: "6"         // hours; 0 is every 30 minutes
    Random rnd = new Random()
    String minutes = rnd.nextInt(60).toString()
    String hours = "*"
    if (every == "0") {
        minutes = "${rnd.nextInt(30)}/30"                         // 7/30 is 7 and 37 minutes past
    } else {
        Integer gap = every.toInteger()
        hours = (rnd.nextInt(gap)..23).step(gap).join(",")
    }
    schedule("${rnd.nextInt(60)} ${minutes} ${hours} * * ?", "scheduledCheck")
    runIn(2, "retryCheck")
}

void refresh() { startCheck() }
void retryCheck() { startCheck() }

void scheduledCheck() {
    if (now() < ((state.holdUntil ?: 0) as Long)) {
        logDebug "Skipping this check: ${device.currentValue('updateStatus')}"
        return
    }
    startCheck()
}

// ---------------------------------------------------------------- 1. sign in

private void startCheck() {
    if (!settings.email || !settings.password) {
        sendIfChanged("updateStatus", "Enter your ${brandInfo().app} email and password in Preferences")
        return
    }
    String token = SIGN_INS[deviceKey()]
    if (token) {
        logDebug "Signing in with the saved token"
        awsPost("cognito-idp", "AWSCognitoIdentityProviderService.InitiateAuth", [
            AuthFlow      : "REFRESH_TOKEN_AUTH",
            ClientId      : brandInfo().clientId,
            AuthParameters: [REFRESH_TOKEN: token]
        ], "onSignIn", [usedToken: true])
    } else {
        passwordSignIn()
    }
}

private void passwordSignIn() {
    logDebug "Signing in with the password"
    BigInteger a = new BigInteger(1024, new SecureRandom())
    awsPost("cognito-idp", "AWSCognitoIdentityProviderService.InitiateAuth", [
        AuthFlow      : "USER_SRP_AUTH",
        ClientId      : brandInfo().clientId,
        AuthParameters: [USERNAME: settings.email.toString().trim(), SRP_A: srpPublic(a).toString(16)]
    ], "onChallenge", [a: a.toString(16)])
}

void onChallenge(resp, data) {
    Map reply = readReply(resp)
    Map c = reply.json?.ChallengeParameters
    if (!reply.ok || reply.json.ChallengeName != "PASSWORD_VERIFIER" || !c) {
        signInFailed(reply)
        return
    }
    String when = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss 'UTC' yyyy", Locale.US))
    String proof = srpProof(new BigInteger(data.a.toString(), 16), poolName(), c, settings.password.toString(), when)
    awsPost("cognito-idp", "AWSCognitoIdentityProviderService.RespondToAuthChallenge", [
        ChallengeName     : "PASSWORD_VERIFIER",
        ClientId          : brandInfo().clientId,
        ChallengeResponses: [
            USERNAME                   : c.USERNAME ?: settings.email.toString().trim(),
            PASSWORD_CLAIM_SECRET_BLOCK: c.SECRET_BLOCK,
            PASSWORD_CLAIM_SIGNATURE   : proof,
            TIMESTAMP                  : when
        ]
    ], "onSignIn", [usedToken: false])
}

void onSignIn(resp, data) {
    Map reply = readReply(resp)
    if (!reply.ok && data?.usedToken && reply.status == 400) {
        logDebug "The saved token wasn't accepted (${reply.why})"
        SIGN_INS.remove(deviceKey())
        passwordSignIn()
        return
    }
    Map result = reply.json?.AuthenticationResult
    if (!reply.ok || !result?.IdToken) {
        signInFailed(reply)
        return
    }
    if (result.RefreshToken) SIGN_INS[deviceKey()] = result.RefreshToken.toString()

    // ------------------------------------------------------------ 2. temporary keys
    Map logins = [("cognito-idp.${REGION}.amazonaws.com/${brandInfo().poolId}".toString()): result.IdToken]
    awsPost("cognito-identity", "AWSCognitoIdentityService.GetId",
        [IdentityPoolId: brandInfo().identityPoolId, Logins: logins], "onIdentity", [logins: logins])
}

void onIdentity(resp, data) {
    Map reply = readReply(resp)
    if (!reply.ok || !reply.json.IdentityId) {
        failed("couldn't get an identity: ${reply.why ?: 'unexpected reply'}")
        return
    }
    awsPost("cognito-identity", "AWSCognitoIdentityService.GetCredentialsForIdentity",
        [IdentityId: reply.json.IdentityId, Logins: data.logins], "onKeys", [:])
}

void onKeys(resp, data) {
    Map reply = readReply(resp)
    Map keys = reply.json?.Credentials
    if (!reply.ok || !keys?.SecretKey) {
        failed("couldn't get access keys: ${reply.why ?: 'unexpected reply'}")
        return
    }

    // ------------------------------------------------------------ 3. read the softener
    String when = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"))
    asynchttpGet("onSofteners", [
        uri        : "https://${API_HOST}${API_PATH}".toString(),
        contentType: "application/json",
        headers    : signedHeaders(keys, when),
        timeout    : 30
    ], [:])
}

void onSofteners(resp, data) {
    Map reply = readReply(resp)
    if (!reply.ok) {
        failed("couldn't read the softener: ${reply.why}")
        return
    }
    def list = reply.json
    if (!(list instanceof List) || !list) {
        failed("no softener found on this ${brandInfo().app} account", false)
        return
    }
    if (list.size() > 1) {
        log.warn "${device.displayName}: the account has ${list.size()} softeners; showing the first"
    }
    Map s = list[0]
    logDebug "Reply: ${s.subMap(LOGGED_KEYS)}"
    if (!(s.salt instanceof Map)) {
        failed("the reply had no salt reading")
        return
    }

    // The lid measures the salt, so its salt readings are wrong while it is off: keep the last ones.
    if (s.lidInPlace != false) {
        // The cloud leaves a side's percentage out when that side is at zero.
        Integer left = toInt(s.salt.leftPercent) ?: 0
        Integer right = toInt(s.salt.rightPercent) ?: 0
        sendIfChanged("saltLeftSide", left, "%")
        sendIfChanged("saltRightSide", right, "%")
        sendIfChanged("saltLevel", Math.min(left, right), "%")
        sendIfChanged("saltDaysRemaining", toInt(s.salt.daysLeft), "days")
        sendIfChanged("saltLeftSideDays", toInt(s.salt.leftDays), "days")
        sendIfChanged("saltRightSideDays", toInt(s.salt.rightDays), "days")
    }
    sendIfChanged("battery", toInt(s.battery), "%")
    if (s.lidInPlace != null) sendIfChanged("lidInPlace", s.lidInPlace ? "yes" : "no")
    sendIfChanged("wifiStrength", s.wifiLevel?.toString()?.toLowerCase())

    [softenerName: s.name, brand: s.brand, ssn: s.ssn, dsn: s.dsn, firmware: s.fwVersion].each { String k, v ->
        if (v && device.getDataValue(k) != v.toString()) device.updateDataValue(k, v.toString())
    }

    if (s.lastUpdate) {
        state.lastReport = s.lastUpdate as Long
        sendIfChanged("lastReport", localTime(state.lastReport as Long))
    }
    state.retries = 0
    state.remove("holdUntil")
    unschedule("retryCheck")
    sendEvent(name: "lastUpdated", value: localTime(now()))
    sendIfChanged("updateStatus", "OK")
    updateHealth()
}

// ---------------------------------------------------------------- when something goes wrong

private void signInFailed(Map reply) {
    if (reply.ok) {
        // Signed in as far as a step the driver has no way to answer, such as a new password.
        failed("${brandInfo().app} asked for a sign-in step this driver can't do (${reply.json?.ChallengeName ?: 'unknown'})", false)
    } else if (reply.type in REFUSED) {
        failed("${brandInfo().app} refused the sign-in (${reply.message.replaceAll(/\.$/, '')}). Check the email and password in Preferences", false)
    } else {
        failed("couldn't sign in: ${reply.why}")
    }
}

/**
 *  Keeps the last readings, says what went wrong and tries again soon. With retry false, someone
 *  has to put it right first, so scheduled checks wait too. Refresh and saving Preferences don't.
 */
private void failed(String why, Boolean retry = true) {
    Integer tries = ((state.retries ?: 0) as Integer) + 1
    state.retries = tries
    sendIfChanged("updateStatus", "Error: ${why}")
    log.warn "${device.displayName}: check failed: ${why}"
    if (!retry) state.holdUntil = now() + HOLD_MS
    if (retry && tries <= RETRY_MINUTES.size()) runIn(60 * (RETRY_MINUTES[tries - 1] as Integer), "retryCheck")
    updateHealth()
}

private void updateHealth() {
    if (!state.lastReport) return
    sendIfChanged("healthStatus", now() - (state.lastReport as Long) < STALE_MS ? "online" : "offline")
}

// ---------------------------------------------------------------- talking to Amazon

private void awsPost(String service, String target, Map body, String callback, Map data) {
    asynchttpPost(callback, [
        uri               : "https://${service}.${REGION}.amazonaws.com/".toString(),
        requestContentType: "application/json",
        contentType       : "application/json",
        headers           : ["Content-Type": "application/x-amz-json-1.1", "X-Amz-Target": target],
        body              : JsonOutput.toJson(body),
        timeout           : 30
    ], data)
}

/** ok and json for a good reply; status, type, message and why (for people) for a bad one. */
private Map readReply(resp) {
    Integer status = resp.getStatus()
    if (status == 200 && !resp.hasError()) {
        try {
            return [ok: true, json: new JsonSlurper().parseText(resp.getData())]
        } catch (e) {
            return [ok: false, status: status, type: "", message: "unreadable reply", why: "the reply couldn't be read"]
        }
    }
    String body = null
    String message = null
    String type = ""
    try { body = resp.getErrorData() } catch (ignored) { }
    try { message = resp.getErrorMessage() } catch (ignored) { }
    try {
        Map err = new JsonSlurper().parseText(body)
        type = (err.__type ?: "").toString().split("#").last()
        message = err.message ?: err.Message ?: message
    } catch (ignored) { }
    message = (message ?: "no details").toString().take(150)
    return [ok: false, status: status, type: type, message: message, why: "HTTP ${status} ${type ? type + ': ' : ''}${message}".toString()]
}

/** The headers for the softener request, signed with the temporary keys (AWS Signature Version 4). */
private static Map signedHeaders(Map keys, String when) {
    String day = when.take(8)
    String scope = "${day}/${REGION}/execute-api/aws4_request"
    Map headers = [
        "host"                : API_HOST,
        "x-amz-content-sha256": hex(sha256([])),
        "x-amz-date"          : when,
        "x-amz-security-token": keys.SessionToken.toString()
    ]
    String names = headers.keySet().join(";")
    String request = (["GET", API_PATH, ""] + headers.collect { k, v -> "${k}:${v}" } + ["", names, headers["x-amz-content-sha256"]]).join("\n")
    String toSign = ["AWS4-HMAC-SHA256", when, scope, hex(sha256([utf8(request)]))].join("\n")
    byte[] key = utf8("AWS4" + keys.SecretKey)
    for (String part in [day, REGION, "execute-api", "aws4_request"]) key = hmac(key, [utf8(part)])
    headers.remove("host")   // signed, but the hub sends its own
    headers["Authorization"] = "AWS4-HMAC-SHA256 Credential=${keys.AccessKeyId}/${scope}, SignedHeaders=${names}, Signature=${hex(hmac(key, [utf8(toSign)]))}".toString()
    return headers
}

// ---------------------------------------------------------------- proving the password (SRP)

private static BigInteger srpPublic(BigInteger a) {
    return BigInteger.valueOf(2).modPow(a, new BigInteger(SRP_N, 16))
}

/**
 *  The proof that the driver knows the password, for Cognito's PASSWORD_VERIFIER challenge.
 *  toByteArray() adds the leading zero byte Cognito expects when the top bit is set.
 */
private static String srpProof(BigInteger a, String pool, Map challenge, String password, String when) {
    BigInteger n = new BigInteger(SRP_N, 16)
    BigInteger g = BigInteger.valueOf(2)
    BigInteger bigB = new BigInteger(challenge.SRP_B.toString(), 16)
    BigInteger salt = new BigInteger(challenge.SALT.toString(), 16)
    String user = challenge.USER_ID_FOR_SRP
    if (bigB.mod(n) == BigInteger.ZERO) throw new IllegalArgumentException("bad sign-in challenge")

    BigInteger k = positive(sha256([n.toByteArray(), g.toByteArray()]))
    BigInteger u = positive(sha256([srpPublic(a).toByteArray(), bigB.toByteArray()]))
    BigInteger x = positive(sha256([salt.toByteArray(), sha256([utf8("${pool}${user}:${password}")])]))
    BigInteger s = bigB.subtract(k.multiply(g.modPow(x, n))).modPow(a.add(u.multiply(x)), n)

    byte[] prk = hmac(u.toByteArray(), [s.toByteArray()])
    byte[] key = hmac(prk, [utf8(SRP_INFO), [1] as byte[]])[0..15] as byte[]
    byte[] proof = hmac(key, [utf8(pool), utf8(user), challenge.SECRET_BLOCK.toString().decodeBase64(), utf8(when)])
    return proof.encodeBase64().toString()
}

private static BigInteger positive(byte[] bytes) { return new BigInteger(1, bytes) }

private static byte[] utf8(String text) { return text.getBytes("UTF-8") }

private static String hex(byte[] bytes) { return bytes.encodeHex().toString() }

private static byte[] sha256(List parts) {
    MessageDigest digest = MessageDigest.getInstance("SHA-256")
    for (byte[] part in parts) digest.update(part)
    return digest.digest()
}

private static byte[] hmac(byte[] key, List parts) {
    Mac mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(key, "HmacSHA256"))
    for (byte[] part in parts) mac.update(part)
    return mac.doFinal()
}

// ---------------------------------------------------------------- helpers

private Map brandInfo() { return BRANDS[settings.brand ?: "harvey"] }

private String poolName() { return brandInfo().poolId.toString().split("_")[1] }

private String deviceKey() { return device.id.toString() }

private static Integer toInt(value) {
    return value == null ? null : Math.round(value.toString().toDouble()).toInteger()
}

private String localTime(Long ms) {
    ZoneId zone = location.timeZone ? location.timeZone.toZoneId() : ZoneId.of("Europe/London")
    return Instant.ofEpochMilli(ms).atZone(zone).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
}

void sendIfChanged(String name, value, String unit = null) {
    if (value == null || device.currentValue(name)?.toString() == value.toString()) return
    String text = "${device.displayName} ${name} is ${value}${unit == '%' ? '%' : unit ? ' ' + unit : ''}"
    Map event = [name: name, value: value, descriptionText: text]
    if (unit) event.unit = unit
    sendEvent(event)
    if (txtEnable) log.info text
}

void logsOff() {
    device.updateSetting("logEnable", [value: "false", type: "bool"])
    log.info "${device.displayName}: debug logging off"
}

private void logDebug(String msg) {
    if (logEnable) log.debug "${device.displayName}: ${msg}"
}

/*
 * Air Things Allview Cloud Interface
 *
 *  Licensed Virtual the Apache License, Version 2.0 (the "License"); you may not use this file except
 *  in compliance with the License. You may obtain a copy of the License at:
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software distributed under the License is distributed
 *  on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License
 *  for the specific language governing permissions and limitations under the License.
 *
 *  Change History:
 *
 *    Date         Who           What
 *    ----         ---           ----
 *    16Oct2022    thebearmay    Code cleanup
 *    16Nov2023    thebearmay    Allow removal of a child device outside of app uninstall
 *    27Dec2026    iamtrep       Log the reason with an unexpected response (a 408 may be a timeout or a dropped connection)
 *    13Dec2026    iamtrep       Optional encrypted storage of the secret and token; token masked on the page, kept out of debug logs
 *    13Dec2026    iamtrep       Pause polling on HTTP 429 (Retry-After, else 5 min doubling to 60 min)
*/

static String version()	{  return '0.1.9'  }
import groovy.transform.Field
import java.net.URLEncoder
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.text.SimpleDateFormat
import java.util.concurrent.ConcurrentHashMap

// Decrypted secrets by "<app id>:<name>" as [ciphertext, plaintext]: decrypt() is slow
@Field static final ConcurrentHashMap<String, List<String>> SECRET_CACHE = new ConcurrentHashMap<>()

// Pause after a 429; the API limits requests per client, so every hub using the same client shares it
@Field static final long RATE_LIMIT_MIN_S = 300
@Field static final long RATE_LIMIT_MAX_S = 3600

definition (
	name: 			"Air Things Cloud", 
	namespace: 		"thebearmay", 
	author: 		"Jean P. May, Jr.",
	description: 	"Air Things Allview Cloud Interface",
	importUrl: "https://raw.githubusercontent.com/thebearmay/hubitat/main/airthings/airThingsCntrl.groovy",
    installOnOpen:  true,
	oauth: 			false,
    iconUrl:        "",
    iconX2Url:      ""
) 

preferences {
   page name: "mainPage"
}


void installed() {
	if(debugEnabled) log.trace "installed()"
    state?.isInstalled = true
    initialize()
}

void updated(){
	if(debugEnabled) log.trace "updated()"
    if(!state?.isInstalled) { state?.isInstalled = true }
	if(debugEnabled) runIn(1800,logsOff)
    storeSecrets([clientSecret: "pwd", temp_token: null])
}

void initialize(){
}

void logsOff(){
     app.updateSetting("debugEnabled",[value:"false",type:"bool"])
}

def mainPage(){
    dynamicPage (name: "mainPage", title: "", install: true, uninstall: true) {
      	if (app.getInstallationState() == 'COMPLETE') { 
	    	section("Main") {
				input "debugEnabled", "bool", title:"Enable Debug Logging:", submitOnChange:true, required:false, defaultValue:false
                if(debugEnabled) {
                    runIn(1800,logsOff)
                }
     	    }
            
            section("<span style='text-decoration:underline;font-weight:bold'>Application Credentials</span>", hideable: false, hidden: false){  
                paragraph "<a href='https://dashboard.airthings.com/integrations/api-integration/add-api-client', target='_blank'>Link to AirThings for ID/Secret</a>"
                input "userName", "text", title: "<b>Airthings API ID:</b>",width:4
                boolean secretStored = !settings?.pwd && hasSecret("clientSecret")
                input "pwd", "password", title: "<b>Airthings Secret${secretStored ? ' (stored, enter only to change it)' : ''}:</b>", width:4
                input "encryptSecrets", "bool", title: "Store the secret and token encrypted", description: encryptSecretsHelp(), defaultValue: false, width:4
                input "authBtn", "button", title: "Create Initial Authorization"
                if(state?.authBtnPushed) {
                    state.authBtnPushed = false
                    authToken = getAuth("initialAuth")
                    apiGet("devices")
                }
                if(hasSecret("temp_token")) {
                    paragraph "<b>Token:</b> ${maskSecret(readSecret("temp_token"))}"
                    paragraph "<b>Expires:</b> ${state?.tokenExpiresDisp}"
                }
                if(hasSecret("temp_token")){
                    input "devBtn", "button", title: "Get Devices"
                    if(state?.devBtnPushed) {
                        state.devBtnPushed = false
                        apiGet("devices")
                    }
                    if (state.numberDevices == null) state.numberDevices = 0
                    paragraph "Found ${state.numberDevices} devices"
                }
            } 
            section("<b><u>Child Device Maintenance</u></b>"){
                /*input "forceCreate","button", title: "Force Device Creation"
                if(state?.forceCreatePushed) {
                    state.forceCreatePushed = false
                    createChildDev("Air-FC001", "Forced", "Air-FC001", "Virtual")
                    createChildDev("Air-FC002", "Forced", "Air-FC002", "Virtual")
                    if(!state.numberDevices) 
                        state.numberDevices = 2
                    else
                        state.numberDevices+=2
                }*/
                if(getChildDevices().size() > 0){
                    def chdList = []
                    getChildDevices().each{
                        chdList.add("$it")
                    }
                    //log.debug chdList
                    input "removeChild", "enum", title:"<b>Remove child device</b>", defaultValue:"None", submitOnChange:true, options:chdList
                    if(removeChild ){
                        getChildDevices().each{
                            if("$it" == "$removeChild")
                                deleteChildDevice(it.getDeviceNetworkId())
                        }
                        app.updateSetting("removeChild",[value:null,type:"enum"])
                    }

                }
            }

           section("Reset Application Name", hideable: true, hidden: true){
               input "nameOverride", "text", title: "New Name for Application", multiple: false, required: false, submitOnChange: true, defaultValue: app.getLabel()
               if(nameOverride != app.getLabel()) app.updateLabel(nameOverride)
           }

	    } else {
		    section("") {
			    paragraph title: "Click Done", "Please click Done to install app before continuing"
		    }
	    }
    }
}


//Begin App Authorization 

void getAuth(command){
    def bodyMap = [grant_type:"client_credentials",client_id:"$userName", client_secret:"${readSecret("clientSecret", "pwd")}","scope": ["read:device:current_values"]]

    def bodyText = JsonOutput.toJson(bodyMap)
	Map requestParams =
	[
        uri:  "https://accounts-api.airthings.com/v1/token",
        requestContentType: 'application/json',
		contentType: 'application/json',
        body: "$bodyText"
	]

    if(debugEnabled)
        log.debug "getAuth - ${command}: POST ${requestParams.uri}"
    try {
        httpPost (requestParams) { resp ->
            if(debugEnabled)
                log.debug "getAuth - ${command} - ${resp.getStatus()}"
            if(resp.getStatus() == 200 || resp.getStatus() == 207){
                if(resp.data){
                        Map jsonData = (HashMap) resp.data
                        writeSecret("temp_token", jsonData.access_token as String)
                        if(debugEnabled) log.debug "Token: ${maskSecret(jsonData.access_token as String)}"
                        state.tokenExpires = (jsonData.expires_in.toLong()*1000) + new Date().getTime().toLong()
                        SimpleDateFormat sdf= new SimpleDateFormat("HH:mm:ss yyyy-MM-dd")
                        state.tokenExpiresDisp = sdf.format(new Date(state.tokenExpires))
                }
            } else {
                log.error "getAuth - ${command} failed, status ${resp.getStatus()}, check API credentials"
            }
        }
    } catch(Exception e) {
        log.error "getAuth - ${command} failed: ${e.message}"
    }
}
// End App Authorization
         
// Begin API

def apiGet (command){
    if(!state.tokenExpires)
        return
    if(state.rateLimitedUntil && now() < (state.rateLimitedUntil as long)) {
        if(debugEnabled) log.debug "apiGet - rate limited, skipping $command"
        return
    }
    if(new Date().getTime().toLong() >= state?.tokenExpires?.toLong() - 3000) //if token has expired or is within 3 seconds of expiring
        getAuth("reAuth")
    // commands should take the form "devices/${devId}/optionalParams
                           
	Map requestParams =
	[
        uri: "https://ext-api.airthings.com/v1/$command",
        headers: [
            Authorization: "Bearer ${readSecret("temp_token")}",
            requestContentType: 'application/json',
		    contentType: 'application/json'
        ]
	]

    if(debugEnabled) 
        log.debug "apiGet - GET ${requestParams.uri}"
    asynchttpGet("getApi", requestParams, [cmd:"${command}"])
    
}

def getApi(resp, data){   
    try {
        if(debugEnabled) 
            log.debug "$resp.properties - $data.cmd - ${resp.getStatus()}"
        if(resp.getStatus() == 200 || resp.getStatus() == 207){
            if(state.rateLimitBackoff) {
                state.remove("rateLimitBackoff")
                state.remove("rateLimitedUntil")
                log.info "getApi - Airthings rate limit cleared, polling resumed"
            }
            if(resp.data){
                if(data.cmd == "devices"){
                    def jsonData = (HashMap) resp.json
                    def numDev = 0
                    jsonData.devices.each{
                        if(debugEnabled) log.debug "${it.id}, ${it.deviceType}, ${it.segment.name}"
                        createChildDev(it.id, it.deviceType, it.segment.name, it.location.name)
                        numDev++
                    }
                    state.numberDevices = numDev
                } else if(data.cmd.contains("latest-samples")) {
                    def start = data.cmd.indexOf('/')+1
                    def end = data.cmd.indexOf('/',start)
                    def devId = data.cmd.substring(start,end)
                    def cd = getChildDevice("${app.id}-$devId")
                    if(cd == null) {
                        log.error "getApi - no child device found for id $devId, was it deleted outside the app?"
                        return
                    }
                    def jsonData = (HashMap) resp.json
                    cd.dataRefresh(jsonData)
                } else {
                    log.error "Unhandled Command: '${data.cmd}'"
                }
            }
        } else if(resp.getStatus() == 401) {
            log.error "getApi - 401 Unauthorized for ${data.cmd}, check API credentials"
        } else if(resp.getStatus() == 429) {
            rateLimited(resp, data.cmd)
        } else {
            // 408 is also what the hub gives when no answer came; its error message then says why
            String reason = resp.hasError() ? resp.getErrorMessage() : null
            log.error "getApi - unexpected response ${resp.getStatus()}${reason ? " ($reason)" : ''} for ${data.cmd}"
        }
    } catch (Exception e) {
        log.error "getApi - $e.message"        
    }
}
                   

void rateLimited(resp, String cmd){
    // polls already in flight when the first 429 arrived must not extend the pause
    if(state.rateLimitedUntil && now() < (state.rateLimitedUntil as long))
        return
    long backoff = state.rateLimitBackoff ? Math.min((state.rateLimitBackoff as long) * 2, RATE_LIMIT_MAX_S) : RATE_LIMIT_MIN_S
    state.rateLimitBackoff = backoff
    Map hdrs = rateLimitHeaders(resp)
    String ra = hdrs.find { k, v -> k.equalsIgnoreCase("Retry-After") }?.value
    long wait = ra?.trim()?.isLong() ? Math.min(Math.max(ra.trim().toLong(), backoff), RATE_LIMIT_MAX_S) : backoff
    state.rateLimitedUntil = now() + wait * 1000
    log.warn "getApi - 429 for ${cmd}: Airthings rate limit reached, polling paused ${wait / 60} min${hdrs ? " ${hdrs}" : ''}"
}

Map rateLimitHeaders(resp){
    // name -> value; values are HeaderEntry objects on 2.5.3 and Strings on 2.5.0
    Map out = [:]
    try {
        resp.getHeaders()?.each { k, v ->
            if("$k" ==~ /(?i).*(ratelimit|retry-after).*/) out["$k"] = v instanceof String ? v : "${v?.value}"
        }
    } catch(Exception e) {
        if(debugEnabled) log.debug "rateLimitHeaders - $e.message"
    }
    return out
}

// End API

void createChildDev(devId, devType, devName, devLoc){
    def cd
    if(!this.getChildDevice("${app.id}-$devId"))
        cd = addChildDevice("thebearmay", "Air Things Device", "${app.id}-$devId", [name: "${devName}", isComponent: true, deviceId:"$devId", label:"$devName"])
    else
        cd = getChildDevice("${app.id}-$devId")
    cd.updateDataValue("deviceId","$devId")
    cd.updateDataValue("deviceType","$devType")
    cd.updateDataValue("location","$devLoc")
    
}

void updateChild(devId){
    apiGet("devices/${devId}/latest-samples")
}

void appButtonHandler(btn) {
    switch(btn) {
          case ("authBtn"):
              state.authBtnPushed = true
              break
          case ("devBtn"):
              state.devBtnPushed = true
              break
          case ("forceCreate"):
              state.forceCreatePushed = true
              break
          default: 
              if(debugEnabled) log.error "Undefined button $btn pushed"
              break
      }
}

void intialize() {

}

void uninstalled(){
    forgetSecrets()
    def chdList = getChildDevices()
    chdList.each{
        deleteChildDevice(it.getDeviceNetworkId())
    }
}

// Begin secret storage
// Adapted from secret-store-app block-version 1 (github.com/iamtrep/hubitat, shared/secret-store-app.groovy):
// encryption is opt-in here (unset counts as off) and warnings use log.warn.
// A secret named n lives in state["nEnc"] (encrypted), in state["n"] (plain, a service's token) or in the
// setting the user types it in (plain). Encrypted secrets can be read only on the hub that encrypted them.

boolean secretsEncrypted() {
    return settings?.encryptSecrets == true
}

String encryptSecretsHelp() {
    return "Keeps the secret and token out of this app's settings and state, so screens, backups and tools that read them " +
        "see only ciphertext. Encrypted secrets can be read only on this hub: before moving to another hub, turn this off " +
        "and save, back up, restore the backup on the new hub, then turn it back on."
}

// "••••" and the last 4 characters
String maskSecret(String v) {
    return v ? "••••" + (v.size() > 8 ? v[-4..-1] : "") : ""
}

// Moves each secret to where the current mode keeps it. names maps a secret's name to the setting the
// user types it in, or to null for a secret received from a service
void storeSecrets(Map<String, String> names) {
    boolean encrypting = secretsEncrypted()
    names.each { String name, String setting ->
        String encName = "${name}Enc".toString()
        String typed = setting ? settings?."${setting}"?.toString() : null
        if (encrypting) {
            String plain = typed ?: (setting ? null : state[name] as String)
            if (plain) writeSecret(name, plain)
            if (typed) app.removeSetting(setting)
            return
        }
        if (state[encName] == null) return
        String plain = typed ?: readSecret(name)
        if (setting) {
            if (plain && !typed) app.updateSetting(setting, [value: plain, type: "password"])
        } else if (plain) {
            state[name] = plain
        }
        state.remove(encName)
        SECRET_CACHE.remove("${app.id}:${name}".toString())
    }
}

// The secret in clear: a value typed in its setting, else the stored one, else null. A ciphertext this hub
// can't decrypt (made on another hub) is removed with a warning, so the caller sees null
String readSecret(String name, String setting = null) {
    String typed = setting ? settings?."${setting}"?.toString() : null
    if (typed) return typed
    if (!setting && state[name] != null) return state[name] as String
    String encName = "${name}Enc".toString()
    String enc = state[encName] as String
    if (!enc) return null
    String key = "${app.id}:${name}".toString()
    List<String> hit = SECRET_CACHE.get(key)
    if (hit != null && hit[0] == enc) return hit[1]
    String plain = null
    try {
        plain = decrypt(enc)
    } catch (Exception ignored) {
        // The hub returns null for another hub's ciphertext; a JDK cipher throws instead
    }
    if (!plain) {
        log.warn "the stored ${name} can't be decrypted on this hub (restored from another hub?); it is cleared"
        state.remove(encName)
        SECRET_CACHE.remove(key)
        return null
    }
    SECRET_CACHE.put(key, [enc, plain])
    return plain
}

// Whether a secret is typed or stored, without decrypting it
boolean hasSecret(String name, String setting = null) {
    if (setting && settings?."${setting}") return true
    return (!setting && state[name] != null) || state["${name}Enc".toString()] != null
}

// Stores a secret received from a service the way the current mode keeps it; null or empty clears it
void writeSecret(String name, String plain) {
    String key = "${app.id}:${name}".toString()
    String encName = "${name}Enc".toString()
    if (!plain) {
        state.remove(name)
        state.remove(encName)
        SECRET_CACHE.remove(key)
        return
    }
    if (secretsEncrypted()) {
        String enc = encrypt(plain)
        state[encName] = enc
        state.remove(name)
        SECRET_CACHE.put(key, [enc, plain])
    } else {
        state[name] = plain
        state.remove(encName)
        SECRET_CACHE.remove(key)
    }
}

// For uninstalled(): drops every cached plaintext of this app
void forgetSecrets() {
    SECRET_CACHE.keySet().removeIf { String k -> k.startsWith("${app.id}:".toString()) }
}
// End secret storage

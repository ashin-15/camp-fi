#!/usr/bin/env bash
set -eu
ROOT=$(cd "$(dirname "$0")/../.." && pwd)

src=$ROOT/android/app/src/main/java/com/campfi/android
T=$(mktemp -d); trap 'rm -rf -- "$T"' EXIT
cd "$T"; export HOME=$T
cat > context.kt <<'KT'
package android.content
class Context(var network: android.net.Network)
KT
cat > wifi.kt <<'KT'
package com.campfi.android.wifi
class WifiIdentityResolver(val ctx: android.content.Context){ suspend fun awaitTargetNetwork(ssid:String): android.net.Network? = ctx.network }
KT
cat > stores.kt <<'KT'
package com.campfi.android.data
import android.content.Context
var reads = 0
var writes = 0
var recorded = mutableListOf<LoginStatus>()
var status = mutableListOf<LoginStatus>()
var messages = mutableListOf<String>()
interface CredentialVault {
 suspend fun get(profileId:String):ProfileCredentials?
 suspend fun updateCookies(profileId:String, cookies:Map<String,String>)
}
class AndroidCredentialVault(ctx:Context): CredentialVault {
 override suspend fun get(profileId:String):ProfileCredentials { reads++; return ProfileCredentials("mock","mock") }
 override suspend fun updateCookies(profileId:String, cookies:Map<String,String>) { writes++ }
}
class StatusRepository(ctx:Context){ suspend fun update(profile: WifiProfile, result:LoginResult){ status.add(result.status); messages.add(result.message) } }
class LoginHistoryRepository(ctx:Context){ suspend fun record(entry:LoginHistoryEntry){recorded.add(entry.status)} }
class ProfileRepository(ctx:Context){ suspend fun findEnabledBySsid(ssid:String): WifiProfile? = null }
KT
cat > net.kt <<'KT'
package android.net
import java.net.*
import java.io.*
data class Reply(val code:Int, val location:String?=null, val body:String="", val failure: String? = null)
class Network(val replies:List<Reply>){
 val calls=mutableListOf<String>()
 var onResponse: (String) -> Unit = {}
 fun openConnection(url:URL):URLConnection {
  check(calls.size < replies.size) { "unexpected call" }
  val answer = replies[calls.size]; calls.add("pending")
  return object:HttpURLConnection(url){
   override fun connect() = Unit
   override fun disconnect() = Unit
   override fun usingProxy()=false
   override fun getResponseCode():Int {
    calls[calls.lastIndex] = requestMethod + ":" + url.path
    onResponse(calls.last())
    when (answer.failure) {
     "offline" -> throw IOException("synthetic network unavailable")
     "cancel" -> throw kotlinx.coroutines.CancellationException("synthetic cancellation")
    }
    return answer.code
   }
   override fun getHeaderField(name:String?)=if (name=="Location") answer.location else null
   override fun getHeaderFields():Map<String,List<String>> = answer.location?.let { mapOf("Location" to listOf(it)) } ?: emptyMap()
   override fun getOutputStream()=ByteArrayOutputStream()
   override fun getInputStream()=ByteArrayInputStream(answer.body.toByteArray())
   override fun getErrorStream()=ByteArrayInputStream(answer.body.toByteArray())
  }
 }
}
KT
cat > check.kt <<'KT'
import android.net.*
import android.content.Context
import com.campfi.android.data.*
import com.campfi.android.service.LoginOperation
import kotlinx.coroutines.runBlocking
fun main(args:Array<String>)=runBlocking {
 val profile = WifiProfile(id="mock",ssid="offline",adapterType=PortalAdapterType.AUTO,approvedHosts=setOf("mock.invalid"))
 val redirect=Reply(302,"https://mock.invalid/login")
 val form=Reply(200,body="""<form method="POST" action="/submit"><input name="user"><input name="pass" type="password"></form>""")
 val ok=Reply(200);val online=Reply(204);val bad=Reply(503)
 suspend fun trial(name:String,replies:List<Reply>,expect:LoginStatus,posts:Int, expectedReads:Int, expectedWrites:Int, history:List<LoginStatus>, expectedMessage:String?=null){
  reads=0;writes=0;recorded.clear();status.clear();messages.clear()
  val net=Network(replies)
  val result=LoginOperation(Context(net)).run(profile,null)
  println("$name: result=${result.status}, calls=${net.calls}, vault reads=$reads, history=$recorded, status=$status")
  check(result.status==expect && net.calls.size==replies.size && net.calls.count{it.startsWith("POST")}==posts)
  check(status==listOf(expect) && recorded==history && reads==expectedReads && writes==expectedWrites)
  if (expectedMessage != null) check(messages==listOf(expectedMessage))
 }
 if (args.isEmpty() || args[0] == "online") trial("already online",listOf(online),LoginStatus.SUCCESS,0,0,0,emptyList(),"Already online.")
 if (args.isEmpty() || args[0] == "normal") trial("normal login",listOf(redirect,form,ok,online),LoginStatus.SUCCESS,1,1,1,listOf(LoginStatus.SUCCESS))
 if (args.isEmpty() || args[0] == "delayed") trial("delayed verification",listOf(redirect,form,ok,bad,bad,online),LoginStatus.SUCCESS,1,1,1,listOf(LoginStatus.SUCCESS))
 if (args.isEmpty() || args[0] == "rejected") {
  for (code in listOf(401,403)) trial("rejected $code",listOf(redirect,form,Reply(code)),LoginStatus.AUTH_FAILED,1,1,0,listOf(LoginStatus.AUTH_FAILED))
 }
 if (args.isEmpty() || args[0] == "ambiguous") {
  trial("offline discovery",listOf(Reply(0,failure="offline")),LoginStatus.NETWORK_ERROR,0,0,0,emptyList(),"The Wi-Fi network is offline.")
  trial("unknown discovery",listOf(bad),LoginStatus.VERIFICATION_FAILED,0,0,0,emptyList(),"The connectivity check was inconclusive.")
  trial("captive without redirect",listOf(Reply(200)),LoginStatus.VERIFICATION_FAILED,0,0,0,emptyList(),"A captive portal was detected without an actionable redirect.")
  trial("lost submission response",listOf(redirect,form,Reply(0,failure="offline"),online),LoginStatus.SUCCESS,1,1,1,listOf(LoginStatus.SUCCESS))
  trial("ambiguous submission response",listOf(redirect,form,bad,online),LoginStatus.SUCCESS,1,1,1,listOf(LoginStatus.SUCCESS))
  trial("shared retry budget",listOf(redirect,bad,form,ok,bad,online),LoginStatus.SUCCESS,1,2,1,listOf(LoginStatus.SUCCESS))
  val unapproved=Reply(200,body="""<form method="POST" action="https://unapproved.invalid/submit"><input name="user"><input name="pass" type="password"></form>""")
  trial("unapproved form destination",listOf(redirect,unapproved),LoginStatus.HOST_NOT_ALLOWED,0,1,0,listOf(LoginStatus.HOST_NOT_ALLOWED))
  trial("persistent verification failure",listOf(redirect,form,ok,bad,bad,bad),LoginStatus.VERIFICATION_FAILED,1,1,0,listOf(LoginStatus.VERIFICATION_FAILED))
  reads=0; writes=0; recorded.clear(); status.clear()
  val original=Network(listOf(redirect,form,ok,Reply(0,failure="offline"),Reply(0,failure="offline"),Reply(0,failure="offline")))
  val replacement=Network(listOf(online))
  val context=Context(original)
  original.onResponse = { if (it == "POST:/submit") context.network = replacement }
  val result=LoginOperation(context).run(profile,null)
  check(result.status==LoginStatus.VERIFICATION_FAILED && original.calls.size==6 && original.calls.count{it.startsWith("POST")}==1)
  check(replacement.calls.isEmpty() && writes==0 && status==listOf(LoginStatus.VERIFICATION_FAILED) && recorded==listOf(LoginStatus.VERIFICATION_FAILED))
  println("network switched: original=${original.calls}, replacement=${replacement.calls}, status=$status")
 }
 if (args.isEmpty() || args[0] == "cancel") {
  reads=0; writes=0; recorded.clear(); status.clear()
  val net=Network(listOf(redirect,form,ok,Reply(0,failure="cancel")))
  try { LoginOperation(Context(net)).run(profile,null); error("cancellation was swallowed") }
  catch (_: kotlinx.coroutines.CancellationException) { }
  check(net.calls.size==4 && net.calls.count{it.startsWith("POST")}==1 && writes==0)
  check(status==listOf(LoginStatus.CANCELLED) && recorded.isEmpty())
  println("cancelled verification: calls=${net.calls}, status=$status")
 }
}
KT
lib=${KOTLIN_LIB:-/usr/share/kotlin/lib}
kotlinc -J-XX:ActiveProcessorCount=2 -J-Xmx512m -J-Djava.io.tmpdir="$T" -cp "$lib/kotlinx-coroutines-core-jvm.jar" -d "$T/classes" ./*.kt "$src"/{data/Models.kt,network/*.kt,portal/*.kt,service/LoginOperation.kt}
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -Xmx128m -XX:ActiveProcessorCount=2 -cp "$T/classes:$lib/kotlin-stdlib.jar:$lib/kotlinx-coroutines-core-jvm.jar" CheckKt "$@"

package com.talkback.app
import com.talkback.core.model.*
import com.talkback.core.session.*
import com.talkback.core.ptt.FloorAdmissionId
import com.talkback.core.signaling.InMemorySignalingHub
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class FloorBoundaryIntegrationTest {
 val hub=InMemorySignalingHub()
 val ns=mutableListOf<TestTalkbackNode>()
 lateinit var sid:String
 val ch="G-A12"
 fun start(n:Int){
   val ids=(1..n).map {ModuleId("M0"+it)}
   val peers=TestTalkbackNode.allPeers(*ids.mapIndexed{i,m->m to (50301+i)}.toTypedArray())
   ids.forEachIndexed{i,m->ns.add(TestTalkbackNode(RuntimeEnvironment.getApplication(),m,50301+i,hub,peers,heartbeatIntervalMs=450,cleanupIntervalMs=650))}
   ns.forEach{it.start()}
 }
 fun call(host:Int=0){
   val h=ns[host]
   h.runtime.configureChannelMembership(ch,ns.map{it.moduleId.value})
   sid=requireNotNull(h.runtime.groupCall(h.localEndpoint,ns.filter{it!=h}.map{it.localEndpoint},ch))
 }
 @After fun stop(){hub.intercept=null;ns.forEach{it.stop()}}
 fun coord(i:Int)=TalkbackRuntime::class.java.getDeclaredField("coordinator").apply{isAccessible=true}.get(ns[i].runtime) as TalkbackCoordinator
 fun <T> read(i:Int,f:(TalkbackSession)->T):T? {
   val c=coord(i)
   val block:()->T? = {
     val m=TalkbackCoordinator::class.java.getDeclaredField("sessions").apply{isAccessible=true}.get(c) as Map<*,*>
     (m[sid] as? TalkbackSession)?.let(f)
   }
   return TalkbackCoordinator::class.java.getDeclaredMethod("runOnCoordinatorSync",Function0::class.java).apply{isAccessible=true}.invoke(c,block) as T?
 }
 fun active(i:Int)=read(i){it.localGroupFloorAdmission.state==LocalFloorAdmissionState.ACTIVE}==true
 fun report(label:String){
   ns.indices.forEach{i->println(label+" M0"+(i+1)+" "+read(i){s->
    "auth="+s.floorAuthorityModuleId+" anchor="+s.anchorModuleId+" state="+s.localGroupFloorAdmission.state+" id="+s.localGroupFloorAdmission.admissionId?.value?.take(7)+" table="+s.memberFloorAdmissionByModule.mapValues{it.value.activeId?.value?.take(7)?:"PENDING"}+" epoch="+s.rosterEpoch
   })}
 }
 fun waitFor(ms:Long,cond:()->Boolean):Boolean{val d=System.currentTimeMillis()+ms;do{if(cond())return true;Thread.sleep(50)}while(System.currentTimeMillis()<d);return false}
 fun ice(){ns.forEach{n->ns.filter{it!=n}.forEach{n.runtime.simulateRemoteIceState(it.moduleId.value,"CONNECTED")}}}
  fun ready(){
  start(3);call()
  if(!waitFor(10_000){ns.forEach{it.runtime.reconcileGroupMeshSync(ch)};ns.indices.all{active(it)}}){report("setup failed");fail("active")}
  ns.forEach{it.runtime.testForceGroupAnchorTopology(ch)}
  connectGroupAnchorIce(ns[0],ns[1],ns[2],ch)
  ice()
 }
 fun owner()=read(0){it.floor.owner()?.key}
 fun pending()=read(2){it.floorOwner.pendingRequest()}
 @Test fun dropFirstRequest(){
  ready()
  val q=LinkedBlockingQueue<FloorPayload>()
  val n=AtomicInteger()
  hub.intercept={p,m,_->if(p.port==50301 && m.type==SignalType.FLOOR_REQUEST){q.add(FloorPayload.decode(m.payload));n.incrementAndGet()==1}else false}
  ns[2].pressPtt(sid)
  val first=requireNotNull(q.poll(2,TimeUnit.SECONDS))
  val retry=q.poll(3,TimeUnit.SECONDS)
  println("RETRY first="+first+" retry="+retry+" owner="+owner()+" mismatch="+ns[0].hasLog{it.contains("FLOOR_ADMISSION_MISMATCH")})
  assertNotNull(retry);assertEquals(first.admissionId,retry!!.admissionId)
 }
 @Test fun lateCancel(){
  ready()
  val q=LinkedBlockingQueue<()->Unit>()
  hub.intercept={p,m,c->when {
    p.port==50301 && m.type==SignalType.FLOOR_REQUEST -> true
    p.port==50301 && m.type==SignalType.FLOOR_REQUEST_CANCEL -> {q.add({hub.deliver(p,m,c)});true}
    else -> false
  }}
  ns[2].pressPtt(sid);val v=requireNotNull(pending()).requestVersion;ns[2].releasePtt(sid)
  val late=requireNotNull(q.poll(2,TimeUnit.SECONDS))
  hub.intercept=null
  ns[2].pressPtt(sid)
  assertTrue("2 granted",waitFor(1800){owner()==ns[2].localEndpoint.key})
  val v2=ns[2].runtime.testFloorRequestVersion(sid)
  val before=owner()
  late();assertTrue(ns[0].waitForLog{it.contains("FLOOR_REQUEST_CANCEL")})
  println("CANCEL v="+v+" v2="+v2+" before="+before+" after="+owner())
  assertEquals(before,owner())
 }
 @Test fun releaseIdentity(){
  ready()
  val q=LinkedBlockingQueue<FloorPayload>()
  hub.intercept={p,m,_->if(p.port==50301 && m.type==SignalType.FLOOR_RELEASE) q.add(FloorPayload.decode(m.payload));false}
  ns[2].pressPtt(sid)
  assertTrue("talk",waitFor(3000){ns[2].runtime.testIsSessionCapturing(sid)})
  val expected=requireNotNull(ns[2].runtime.testActiveAdmissionId(sid,"M03"))
  Thread.sleep(80)
  ns[2].releasePtt(sid)
  val sent=requireNotNull(q.poll(2,TimeUnit.SECONDS))
  println("RELEASE expected="+expected+" sent="+sent)
  assertEquals(expected,sent.admissionId)
 }
 @Test fun oldGrant(){
  ready()
  val q=LinkedBlockingQueue<()->Unit>()
  hub.intercept={p,m,c->if(p.port==50303 && m.type==SignalType.FLOOR_GRANTED){q.add({hub.deliver(p,m,c)});true}else false}
  val old=ns[2].runtime.testActiveAdmissionId(sid,"M03")
  ns[2].pressPtt(sid)
  val delayed=requireNotNull(q.poll(2,TimeUnit.SECONDS))
  stop();ns.clear();ready()
  val fresh=ns[2].runtime.testActiveAdmissionId(sid,"M03")
  assertNotEquals(old,fresh)
  hub.intercept={_,m,_->m.type==SignalType.FLOOR_REQUEST}
  ns[2].pressPtt(sid);assertNotNull(pending())
  delayed();Thread.sleep(160)
  println("OLD_GRANT old="+old+" fresh="+fresh+" authorityOwner="+owner()+" member="+read(2){it.floor.owner()?.key}+" ptt="+read(2){it.ptt.state}+" capturing="+ns[2].runtime.testIsSessionCapturing(sid))
  assertNull(read(2){it.floor.owner()})
 }
 @Test fun oldRelease(){
  ready()
  val q=LinkedBlockingQueue<()->Unit>()
  hub.intercept={p,m,c->if(p.port==50301 && m.type==SignalType.FLOOR_RELEASE){q.add({hub.deliver(p,m,c)});true}else false}
  ns[2].pressPtt(sid);assertTrue(waitFor(1900){ns[2].runtime.testIsSessionCapturing(sid)})
  val old=ns[2].runtime.testActiveAdmissionId(sid,"M03")
  ns[2].releasePtt(sid)
  val delayed=requireNotNull(q.poll(2,TimeUnit.SECONDS))
  stop();ns.clear();ready()
  val fresh=ns[2].runtime.testActiveAdmissionId(sid,"M03")
  assertNotEquals(old,fresh)
  ns[2].pressPtt(sid);assertTrue(waitFor(1900){ns[2].runtime.testIsSessionCapturing(sid)})
  val before=owner()
  delayed();Thread.sleep(130)
  println("OLD_RELEASE old="+old+" fresh="+fresh+" before="+before+" after="+owner())
  assertEquals(before,owner())
 }
 @Test fun denyShouldClear(){
  ready()
  val q=LinkedBlockingQueue<()->Unit>()
  hub.intercept={p,m,c->when {
   p.port==50303 && m.type==SignalType.FLOOR_DENY -> {q.add({hub.deliver(p,m,c)});true}
   p.port==50303 && (m.type==SignalType.HELLO || m.type==SignalType.FLOOR_GRANTED) -> true
   else -> false
  }}
  ns[1].pressPtt(sid);assertTrue("M02 talks",waitFor(1900){ns[1].runtime.testIsSessionCapturing(sid)})
  ns[2].pressPtt(sid)
  val denied=requireNotNull(q.poll(2,TimeUnit.SECONDS))
  val v=pending()?.requestVersion
  hub.intercept=null;denied()
  assertTrue("denied",waitFor(1000){read(2){it.ptt.state.name}=="IDLE"})
  val p=pending()
  println("DENY before="+v+" pendingAfter="+p?.requestVersion+" validAfter="+read(2){s->p?.let{s.floorOwner.tokens.validTokenFor(it.token.identity)!=null}})
  assertNull(p)
 }
}


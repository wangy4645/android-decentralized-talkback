package com.talkback.app
import com.talkback.core.model.*
import com.talkback.core.session.*
import com.talkback.core.ptt.*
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
class FloorLiveReviewIntegrationTest {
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
  if(!waitFor(6500){ns.forEach{it.runtime.reconcileGroupMeshSync(ch)};ns.indices.all{active(it)}}){report("setup failed");fail("active")}
  ns.forEach{it.runtime.testForceGroupAnchorTopology(ch)}
  connectGroupAnchorIce(ns[0],ns[1],ns[2],ch)
  ice()
 }
 fun owner()=read(0){it.floor.owner()?.key}
 fun pending()=read(2){it.floorOwner.pendingRequest()}
  fun takeFloor():FloorPayload {
   ns[2].pressPtt(sid)
   assertTrue("talk",waitFor(2500){ns[2].runtime.testIsSessionCapturing(sid)})
   val a=ns[2].runtime.testActiveAdmissionId(sid,"M03")!!
   val req=ns[2].runtime.testFloorRequestVersion(sid)!!
   return read(2){s->FloorPayload(s.floor.version(),s.floor.epoch(),EndpointPriority.NORMAL,ns[2].localEndpoint.key,requestVersion=req,admissionId=a)}!!
 }
 fun deliver(type:SignalType,payload:FloorPayload){
   val msg=TalkbackCoordinator::class.java.getDeclaredMethod("buildSignedEnvelope",SignalType::class.java,EndpointAddress::class.java,EndpointAddress::class.java,String::class.java,String::class.java).apply{isAccessible=true}.invoke(coord(0),type,ns[0].localEndpoint,ns[2].localEndpoint,sid,payload.encode()) as SignalEnvelope
   hub.deliver(TestTalkbackNode.peerTarget(50303),msg,ns[0].channel)
   read(2){it.ptt.state}
 }
 fun rawReady(){
   start(3);call()
   assertTrue("active",waitFor(7000){ns.forEach{it.runtime.reconcileGroupMeshSync(ch)};ns.indices.all{active(it)}})
   ice();Thread.sleep(1600)
   ns[0].runtime.testRebroadcastHello()
   Thread.sleep(300)
   println("natural ready="+ns.indices.map{i->ns[i].runtime.testGroupFloorControlObserved(sid)}+" epochs="+ns.indices.map{i->read(i){it.floor.epoch()}})
 }
 @Test fun authorityFirst(){
   rawReady()
   ns[0].pressPtt(sid)
   val ok=waitFor(1200){ns[0].runtime.testIsSessionCapturing(sid)}
   println("M01 capture="+ok+" owner="+owner()+" gate="+ns[0].hasLog{it.contains("FLOOR_CONTROL_NOT_OBSERVED")})
   assertTrue(ok)
 }
 @Test fun memberFirst(){
   rawReady(); ns[2].pressPtt(sid)
   val ok=waitFor(1500){ns[2].runtime.testIsSessionCapturing(sid)}
   println("M03 capture="+ok+" owner="+owner()+" gate="+ns[2].hasLog{it.contains("FLOOR_CONTROL_NOT_OBSERVED")})
   assertTrue(ok)
 }
 @Test fun latePreemptedDuringNextPress(){
    ready();val old=takeFloor();ns[2].releasePtt(sid)
    assertTrue(waitFor(1500){owner()==null})
    val q=LinkedBlockingQueue<()->Unit>()
    hub.intercept={p,m,c->if(p.port==50301 && m.type==SignalType.FLOOR_REQUEST){q.add({hub.deliver(p,m,c)});true}else false}
    ns[2].pressPtt(sid)
    val resume=requireNotNull(q.poll(1,TimeUnit.SECONDS));val next=requireNotNull(pending()).requestVersion
    deliver(SignalType.FLOOR_PREEMPTED,old);Thread.sleep(80)
    val st=read(2){it.ptt.state}
    hub.intercept=null;resume();Thread.sleep(240)
    println("PREEMPTED old="+old.requestVersion+" new="+next+" beforeGrant="+st+" after="+read(2){it.ptt.state}+" owner="+owner()+" capture="+ns[2].runtime.testIsSessionCapturing(sid))
    assertEquals(PttState.REQUEST_FLOOR,st)
 }
 @Test fun preemptWithoutVersion(){
    ready();val old=takeFloor()
    deliver(SignalType.FLOOR_PREEMPTED,old.copy(requestVersion=null));Thread.sleep(80)
    println("noVersion state="+read(2){it.ptt.state}+" capture="+ns[2].runtime.testIsSessionCapturing(sid))
    assertTrue(ns[2].runtime.testIsSessionCapturing(sid))
 }
 @Test fun duplicateNotification(){
    ready();val old=takeFloor()
    deliver(SignalType.FLOOR_PREEMPTED,old);Thread.sleep(80)
    val first=ns[2].runtime.consumeFloorPreempted(sid)
    deliver(SignalType.FLOOR_PREEMPTED,old);Thread.sleep(80)
    val second=ns[2].runtime.consumeFloorPreempted(sid)
    println("preempted flags="+first+","+second)
    assertTrue(first);assertFalse(second)
 }
}

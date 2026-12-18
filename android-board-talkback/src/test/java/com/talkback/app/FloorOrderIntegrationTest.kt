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
class FloorOrderIntegrationTest {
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
 @Test fun authorityCancelRelease(){
  ready()
  val release=LinkedBlockingQueue<SignalEnvelope>()
  hub.intercept={p,m,_->when{
    m.type==SignalType.HELLO->true
    p.port==50303 && m.type==SignalType.FLOOR_GRANTED->true
    p.port==50302 && m.type==SignalType.FLOOR_RELEASE->{release.add(m);false}
    else->false
  }}
  ns[2].pressPtt(sid)
  assertTrue("observer has grant",waitFor(1600){read(1){it.floor.owner()?.key}==ns[2].localEndpoint.key})
  ns[2].releasePtt(sid)
  val msg=requireNotNull(release.poll(2,TimeUnit.SECONDS))
  Thread.sleep(100)
  val ignored=ns[1].hasLog{it.contains("FLOOR_RELEASE_IGNORED")}
  println("cancel after grant: authorityOwner="+owner()+" observerOwner="+read(1){it.floor.owner()?.key}+" releaseIgnored="+ignored+" releaseFrom="+msg.from.key+" release="+msg.payload)
  assertNull(read(1){it.floor.owner()})
 }
 @Test fun withoutAdmission(){
   ready();val old=takeFloor()
   deliver(SignalType.FLOOR_PREEMPTED,old.copy(admissionId=null))
   Thread.sleep(100)
   println("missingAdmission ptt="+read(2){it.ptt.state}+" capture="+ns[2].runtime.testIsSessionCapturing(sid))
   assertTrue(ns[2].runtime.testIsSessionCapturing(sid))
 }
 @Test fun noRequestVersion(){
  ready()
  hub.intercept={_,m,_->m.type==SignalType.FLOOR_REQUEST}
  ns[2].pressPtt(sid);val req=requireNotNull(pending())
  deliver(SignalType.FLOOR_GRANTED,FloorPayload(1,0,EndpointPriority.NORMAL,ns[2].localEndpoint.key,admissionId=req.admissionId))
  Thread.sleep(100)
  println("missingReqVer ptt="+read(2){it.ptt.state}+" capture="+ns[2].runtime.testIsSessionCapturing(sid))
  assertFalse(ns[2].runtime.testIsSessionCapturing(sid))
 }
}

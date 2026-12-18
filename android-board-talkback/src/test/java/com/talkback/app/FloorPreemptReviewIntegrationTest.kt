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
class FloorPreemptReviewIntegrationTest {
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
 fun preempt(grantFirst:Boolean){
   ready()
   val old=takeFloor()
   val other=ns[2].runtime.testActiveAdmissionId(sid,"M02")!!
   val grant=FloorPayload(old.floorVersion+1,old.floorEpoch+1,EndpointPriority.DISPATCH,ns[1].localEndpoint.key,requestVersion=2L,admissionId=other)
   hub.intercept={p,m,_->p.port==50303 && m.type==SignalType.HELLO}
   if(grantFirst)deliver(SignalType.FLOOR_GRANTED,grant)
   deliver(SignalType.FLOOR_PREEMPTED,old)
   if(!grantFirst)deliver(SignalType.FLOOR_GRANTED,grant)
   Thread.sleep(100)
   val flag=ns[2].runtime.consumeFloorPreempted(sid)
   val state=read(2){it.ptt.state}
   val capture=ns[2].runtime.testIsSessionCapturing(sid)
   println("grantFirst="+grantFirst+" ptt="+state+" capture="+capture+" event="+flag+" owner="+read(2){it.floor.owner()?.key})
   assertFalse(capture);assertEquals(PttState.IDLE,state);assertTrue(flag)
 }
 @Test fun grantFirst(){preempt(true)}
 @Test fun preemptedFirst(){preempt(false)}
 @Test fun latePreempted(){
    ready();val old=takeFloor();ns[2].releasePtt(sid)
    assertTrue(waitFor(1500){owner()==null})
    val current=takeFloor()
    assertNotEquals(old.requestVersion,current.requestVersion)
    deliver(SignalType.FLOOR_PREEMPTED,old);Thread.sleep(100)
    val state=read(2){it.ptt.state}
    val capture=ns[2].runtime.testIsSessionCapturing(sid)
    println("latePreempted state="+state+" capture="+capture)
    assertEquals(PttState.TALK,state);assertTrue(capture);assertFalse(ns[2].runtime.consumeFloorPreempted(sid))
 }
 @Test fun duplicateAfterRelease(){
    ready()
    val old=takeFloor()
    val other=ns[2].runtime.testActiveAdmissionId(sid,"M02")!!
    val grant=FloorPayload(old.floorVersion+1,old.floorEpoch+1,EndpointPriority.DISPATCH,ns[1].localEndpoint.key,requestVersion=2L,admissionId=other)
    hub.intercept={p,m,_->p.port==50303 && m.type==SignalType.HELLO}
    deliver(SignalType.FLOOR_GRANTED,grant)
    deliver(SignalType.FLOOR_PREEMPTED,old)
    assertTrue(waitFor(500){ns[2].runtime.consumeFloorPreempted(sid)})
    ns[2].releasePtt(sid)
    deliver(SignalType.FLOOR_PREEMPTED,old)
    assertFalse(waitFor(300){ns[2].runtime.consumeFloorPreempted(sid)})
 }
 @Test fun preemptBeforeOwnDelayedGrant(){
    ready()
    val grants=LinkedBlockingQueue<SignalEnvelope>()
    hub.intercept={p,m,c->if(p.port==50303 && m.type==SignalType.FLOOR_GRANTED){grants.add(m);true}else p.port==50303 && m.type==SignalType.HELLO}
    ns[2].pressPtt(sid)
    val msg=requireNotNull(grants.poll(2,TimeUnit.SECONDS))
    val old=FloorPayload.decode(msg.payload)
    val current=requireNotNull(pending())
    assertEquals(current.requestVersion,old.requestVersion)
    assertEquals(current.admissionId,old.admissionId)
    deliver(SignalType.FLOOR_PREEMPTED,old)
    Thread.sleep(55)
    assertEquals(PttState.IDLE,read(2){it.ptt.state})
    assertNull(pending())
    ns[2].channel.deliver(msg,TestTalkbackNode.peerTarget(50301))
    val captured=waitFor(650){ns[2].runtime.testIsSessionCapturing(sid)}
    assertFalse("delayed grant started capture after matching PREEMPTED",captured)
 }
 @Test fun releasedGrantNotice(){
   ready();val old=takeFloor()
   ns[2].releasePtt(sid)
   assertTrue(waitFor(1500){owner()==null})
   deliver(SignalType.FLOOR_PREEMPTED,old);Thread.sleep(80)
   assertFalse(ns[2].runtime.consumeFloorPreempted(sid))
 }
 @Test fun pressAfterUnconsumedNotice(){
   ready(); val old=takeFloor()
   deliver(SignalType.FLOOR_PREEMPTED,old);Thread.sleep(80)
   assertEquals(PttState.IDLE,read(2){it.ptt.state})
   ns[2].releasePtt(sid)
   ns[2].pressPtt(sid)
   assertFalse(ns[2].runtime.consumeFloorPreempted(sid))
 }
 @Test fun rollback(){
   val fo=FloorOwner(FloorState(EndpointPriority.DISPATCH))
   val a=EndpointAddress(ModuleId("M01"),EndpointId("E01"))
   val b=EndpointAddress(ModuleId("M02"),EndpointId("E01"))
   fun arbitrate(who:EndpointAddress,pri:EndpointPriority)=fo.arbitrateRequest("g",who,who,1,0,pri,pri,123L,FloorArbitrator(),who==b,who.key)
   assertTrue(arbitrate(a,EndpointPriority.NORMAL) is FloorArbitrationOutcome.FreshGrant)
   val pending=fo.beginRequest("g",b,EndpointPriority.DISPATCH,0,1,b.key)
   val before=fo.captureArbitrationRollbackSnapshot(pending.token.identity)
   val outcome=arbitrate(b,EndpointPriority.DISPATCH) as FloorArbitrationOutcome.FreshGrant
   assertEquals(FloorGrantResult.PREEMPTED,outcome.grantResult)
   assertEquals(a.key,outcome.preemptedGrant?.requesterKey)
   val d=outcome.decision
   val fail=fo.commitGrant("g",FloorGrantCompletion(b,d.floorVersion,d.floorEpoch,d.effectivePriority,requestVersion=99L,admissionId=b.key,alreadyGranted=true),pending.token.identity)
   assertEquals(FloorCommitResult.DISCARDED,fail.result)
   fo.rollbackArbitration(before)
   assertEquals(before,fo.captureArbitrationRollbackSnapshot(pending.token.identity))
   assertTrue(arbitrate(a,EndpointPriority.NORMAL) is FloorArbitrationOutcome.ResendGrant)
   val retry=arbitrate(b,EndpointPriority.DISPATCH)
   println("rollback visible state restored; challenger retry="+retry)
   assertTrue(retry is FloorArbitrationOutcome.FreshGrant)
 }
}

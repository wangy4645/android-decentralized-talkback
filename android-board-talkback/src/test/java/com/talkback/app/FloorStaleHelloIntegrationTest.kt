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
class FloorStaleHelloIntegrationTest {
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
   println("natural ready="+ns.indices.map{i->ns[i].runtime.testGroupFloorControlObserved(sid)}+" epochs="+ns.indices.map{i->read(i){it.floor.epoch()}})
 }
 @Test fun staleControlDuringRejoin(){
   rawReady()
   val first=takeFloor()
   assertTrue(waitFor(2500){read(2){s->
    val cache=TalkbackCoordinator::class.java.getDeclaredField("lastSeenAuthorityFloorSnapshotByChannel").apply{isAccessible=true}.get(coord(2)) as Map<*,*>
    (cache[ch] as? FloorSnapshotDigest)?.ownerKey==ns[2].localEndpoint.key
   }==true})
   val saved=LinkedBlockingQueue<()->Unit>()
   hub.intercept={p,m,c->
     if (p.port==50303 && m.type==SignalType.HELLO) {
       if (m.from.moduleId.value=="M01") {
         saved.add({
           ns[2].channel.deliver(m,com.talkback.core.signaling.PeerTarget(c.host,c.localPort))
         })
       }
       true
     } else false
   }
   ns[0].runtime.testRebroadcastHello()
   val oldHello=requireNotNull(saved.poll(1200,TimeUnit.MILLISECONDS))
   hub.intercept={p,m,_->p.port==50303 && m.type==SignalType.HELLO}
   ns[2].releasePtt(sid);assertTrue(waitFor(1800){owner()==null})
   ns[2].runtime.testDropLocalGroupSession(sid)
   assertTrue(ns[2].waitForLog{it.contains("TEST_DROP_LOCAL_GROUP_SESSION")})
   ns[0].runtime.testEvictGroupMemberAtomic(sid,"M03")
   ns[2].refreshDiscovery()
   assertTrue("rejoined",waitFor(6000){ns[0].runtime.reconcileGroupMeshSync(ch);ns[0].runtime.testRunE4RejoinAdmission(sid,"M03");active(2)})
   val fresh=ns[2].runtime.testActiveAdmissionId(sid,"M03")
   assertNotEquals(first.admissionId,fresh)
   val gate=read(2){it.groupFloorControlObservedAdmissionId != null}
   println("old="+first.admissionId+" new="+fresh+" authority="+read(0){it.floor.snapshot()}+" observed="+gate+" local="+read(2){it.floor.snapshot()})
   assertFalse("stale cache authorized a new admission",gate==true)
   oldHello()
   hub.intercept={p,m,_->p.port==50303 && m.type==SignalType.HELLO}
   Thread.sleep(100)
   val observed=read(2){it.groupFloorControlObservedAdmissionId}
   println("late wire HELLO after E4 -> observed="+observed+" floor="+read(2){it.floor.snapshot()})
   assertNull("old in-flight HELLO marked new admission ready",observed)
 }
}

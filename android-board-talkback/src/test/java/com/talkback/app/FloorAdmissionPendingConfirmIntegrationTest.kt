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
class FloorAdmissionPendingConfirmIntegrationTest {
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
  @Test fun oldHigherEpochAfterRestart(){
  start(4);call()
  assertTrue(waitFor(3000){ns.indices.all{active(it)}})
  val first=ns[1].runtime.testActiveAdmissionId(sid,"M03")
  val oldSid=sid
  val q=LinkedBlockingQueue<()->Unit>()
  hub.intercept={p,m,c->if(p.port==50302&&m.type==SignalType.GROUP_INVITE&&m.payload.contains("floorAdmissionFacts")&& (GroupSessionPayload.decode(m.payload)?.membershipSnapshot?.rosterEpoch?:0L)>1L){q.add({hub.deliver(p,m,c)});true}else false}
  ns[0].runtime.testEvictGroupMemberAtomic(sid,"M04")
  assertTrue(ns[0].runtime.testSendMembershipSnapshotInvite(sid,"M02"))
  val old=requireNotNull(q.poll(1,TimeUnit.SECONDS))
  report("old")
  stop();ns.clear()
  val confirmations=LinkedBlockingQueue<()->Unit>()
  hub.intercept={p,m,c->if(p.port==50302&&m.type==SignalType.GROUP_INVITE&&m.payload.contains("floorAdmissionFacts")){confirmations.add({hub.deliver(p,m,c)});true}else false}
  start(3);call()
  assertTrue(waitFor(3000){active(2)&&read(1){it.localGroupFloorAdmission.state}==LocalFloorAdmissionState.ACCEPT_SENT && confirmations.size>=1 && ns[0].runtime.testActiveAdmissionId(sid,"M02")!=null})
  ns.forEach{it.runtime.testConfigureSplitGroupAuthority(ch,"M01","M02")}
  val current=ns[0].runtime.testActiveAdmissionId(sid,"M03")
  assertNotEquals(first,current)
  assertEquals(oldSid,sid)
  report("new")
  hub.intercept=null;old();Thread.sleep(125)
  report("after")
  println("seen old="+ns[1].hasLog{it.contains("snapshotApplied rosterEpoch=2")})
    while(confirmations.isNotEmpty()){confirmations.poll()?.invoke()};repeat(2){assertTrue(ns[0].runtime.testSendMembershipSnapshotInvite(sid,"M02"));Thread.sleep(100)}
  report("resync")
  println("watermark="+read(1){it.floorAdmissionFactsEpochWatermark})
  assertEquals(current,ns[1].runtime.testActiveAdmissionId(sid,"M03"))
 }
}



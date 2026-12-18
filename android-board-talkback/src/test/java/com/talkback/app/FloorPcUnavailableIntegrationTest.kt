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
class FloorPcUnavailableIntegrationTest {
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
@Test fun bootstrap(){
  val events=CopyOnWriteArrayList<String>()
  hub.intercept={p,m,_->if(p.port==50301 && m.type==SignalType.GROUP_ACCEPT || m.from.moduleId.value=="M01" && m.type==SignalType.GROUP_INVITE){
   if(m.type==SignalType.GROUP_ACCEPT){val a=GroupPcLineageWire.parseGroupAccept(m.payload);events.add("ACCEPT from="+m.from.moduleId.value+" lineage="+a.offerLineageId+" admission="+a.admissionId)}
   else {val a=GroupSessionPayload.decode(m.payload);events.add("INVITE to="+p.port+" lineage="+a?.offerLineageId+" admission="+a?.admissionId+" facts="+a?.membershipSnapshot?.floorAdmissionFactsByModuleId)}
  };false}
  start(3);call()
    var reported=false
  val ok=waitFor(5500){ns.forEach{it.runtime.reconcileGroupMeshSync(ch)};   if(!reported && ns[0].hasLog{it.contains("targetPcLineage=-1 result=PC_UNAVAILABLE")}){
      reported=true
      read(0){s->
        val remote=ModuleId("M03")
        val obligation=PairwiseMeshAdmissionSupport.obligationForRemotePeer(s,remote)
        val should=PairwiseMeshAdmissionActivationSupport.shouldUsePairwiseAdmissionInvite(s,remote)
        val inflight=OutboundGroupInviteAttemptSupport.isRemoteSignalingInFlight(s,"M03")
        println("CHECK shouldIssue="+should+" flight="+inflight+" obligation="+obligation+" active="+s.memberFloorAdmissionByModule["M03"])
      }
   }
   ns.indices.all{active(it)}}
  if(reported)println("recovered="+ok+" reissue="+ns[0].hasLog{it.contains("GPLB_PC_UNAVAILABLE_RECOVERY")}); if(!ok){
    report("setup")
    events.take(26).forEach{println(it)}
    ns.forEach{n->synchronized(n.logs){n.logs.filter{it.contains("ADMISSION_")&&it.contains("FLOOR") || it.contains("GROUP_ACCEPT_EXEC") || it.contains("GPLB_") || it.contains("GROUP_ACCEPT_HANDOFF") || it.contains("ACCEPT_FENCED")}.takeLast(30).forEach{println(n.moduleId.value+" "+it)}}}
  }
  assertTrue(ok)
 }
}


import {AsyncLocalStorage} from 'node:async_hooks';
export const submissionScope=new AsyncLocalStorage();
export function observeMessages(session,book,emit,after=()=>{},opts={}){
 const tags=new WeakMap();const liveIds=new WeakMap();const queueIds=new WeakMap();const queued={steering:[],followUp:[]};const agent=session.agent;
 const parseSkill=typeof opts.parseSkillBlock==='function'?opts.parseSkillBlock:null;
 const PI_IMAGE_HINT_TAIL_RE=/(?:\s*(?:\[Image: original \d+x\d+, displayed at \d+x\d+\. Multiply coordinates by \d+(?:\.\d+)? to map to original image\.\]|\[Image converted from [^\r\n\]]+ to [^\r\n\]]+\.\]|\[Image omitted: [^\r\n\]]+\]))+\s*$/;
 const stripPiImageHints=value=>typeof value==='string'&&value.includes('[Image')?value.replace(PI_IMAGE_HINT_TAIL_RE,''):value;
 const rawUserText=message=>typeof message?.content==='string'?message.content:(message?.content??[]).filter(b=>b.type==='text').map(b=>b.text).join('\n');
 const skillMeta=message=>{
  if(message?.role==='custom'&&message.customType==='skill-prompt'&&message.details?.name){
   return {name:'skill:'+message.details.name,userMessage:message.details.args??''};
  }
  if(!parseSkill||message?.role!=='user')return undefined;
  const raw=rawUserText(message);if(!raw.startsWith('<skill '))return undefined;
  const parsed=parseSkill(raw);return parsed?{name:parsed.name,userMessage:parsed.userMessage??''}:undefined;
 };
 let activeAssistantId;let seq=0;const claimedIds=new Set();
 const uniqueNaturalId=message=>{
  if(!message||typeof message!=='object')return undefined;
  if(typeof message.id==='string'&&message.id){claimedIds.add(message.id);return message.id;}
  if(typeof message.timestamp!=='number')return undefined;
  const base=`${message.role??'message'}-${message.timestamp}`;
  if(!claimedIds.has(base)){claimedIds.add(base);return base;}
  let candidate;
  do{seq+=1;candidate=`${base}-${seq}`;}while(claimedIds.has(candidate));
  claimedIds.add(candidate);
  return candidate;
 };
 const findEntry=(entries,message)=>{
  if(!message||typeof message!=='object')return undefined;
  if(message.role==='compactionSummary'||message.role==='branchSummary'){
   const target=message.role==='compactionSummary'?'compaction':'branch_summary';
   const ts=typeof message.timestamp==='number'?message.timestamp:NaN;
   for(let i=entries.length-1;i>=0;i--){
    const e=entries[i];
    if(e?.type!==target)continue;
    const ets=typeof e.timestamp==='string'?Date.parse(e.timestamp):typeof e.timestamp==='number'?e.timestamp:NaN;
    if((!Number.isNaN(ts)&&ets===ts)||(typeof message.summary==='string'&&e.summary===message.summary))return e;
   }
   return undefined;
  }
  return entries.find(e=>e.type==='message'&&e.message===message);
 };
 const assignId=message=>{
  if(!message||typeof message!=='object')return undefined;
  if(tags.has(message))return tags.get(message);
  let id=liveIds.get(message);
  if(id)return id;
  if(message.role==='compactionSummary'||message.role==='branchSummary'){
   const entry=findEntry(session.sessionManager?.getEntries?.()??[],message);
   if(entry?.id){liveIds.set(message,entry.id);claimedIds.add(entry.id);return entry.id;}
  }
  id=uniqueNaturalId(message);
  if(!id){
   const entries=session.sessionManager?.getEntries?.()??[];
   const entry=findEntry(entries,message);
   id=entry?.id??crypto.randomUUID();
   claimedIds.add(id);
  }
  liveIds.set(message,id);
  return id;
 };
 const hasDirectQueueAccess=()=>Array.isArray(agent?.steeringQueue?.messages)&&Array.isArray(agent?.followUpQueue?.messages);
 const displayText=message=>{
  const raw=stripPiImageHints(rawUserText(message));const skill=skillMeta(message);
  return skill?(skill.userMessage?`/${skill.name} ${stripPiImageHints(skill.userMessage)}`:`/${skill.name}`):raw;
 };
 const queue=()=>{
  const direct=hasDirectQueueAccess();
  const total=queued.steering.length+queued.followUp.length;
  const removable=direct||(total===1&&typeof session.clearQueue==='function');
  return Object.fromEntries(Object.entries(queued).map(([name,items])=>[name,items.map(message=>{
   const skill=skillMeta(message);
   return {id:queueIds.get(message),message:displayText(message),canRemove:removable,...(skill?{_skillBlock:skill}:{}),...(tags.has(message)?{clientUserMessageId:tags.get(message)}:{})};
  })]));
 };
 const queueChanged=()=>emit({type:'luma_queue',queue:queue()});
 const removeQueued=(id,expectedClientId)=>{
  if(typeof id!=='string'||!id)return {removed:false,reason:'invalid_id',queuedMessages:queue()};
  let bucket=null;let trackedIdx=-1;
  for(const name of ['steering','followUp']){
   const idx=queued[name].findIndex(m=>queueIds.get(m)===id);
   if(idx!==-1){bucket=name;trackedIdx=idx;break;}
  }
  if(bucket===null)return {removed:false,reason:'not_found',queuedMessages:queue()};
  const target=queued[bucket][trackedIdx];
  const clientId=tags.get(target);
  if(expectedClientId&&clientId!==expectedClientId){
   return {removed:false,reason:'mismatch',queuedMessages:queue()};
  }
  const liveQueue=bucket==='steering'?agent?.steeringQueue:agent?.followUpQueue;
  if(Array.isArray(liveQueue?.messages)){
   const prevLen=liveQueue.messages.length;
   const liveIdx=liveQueue.messages.indexOf(target);
   if(liveIdx===-1){
    queued[bucket].splice(trackedIdx,1);
    queueChanged();
    return {removed:false,reason:'already_started',queuedMessages:queue()};
   }
   liveQueue.messages.splice(liveIdx,1);
   const displayList=bucket==='steering'?session._steeringMessages:session._followUpMessages;
   if(Array.isArray(displayList)){
    const raw=rawUserText(target);
    let dIdx=-1;
    if(displayList.length===prevLen&&displayList[liveIdx]===raw){
     dIdx=liveIdx;
    }else{
     dIdx=displayList.indexOf(raw);
     if(dIdx===-1&&displayList.length===prevLen&&liveIdx<displayList.length)dIdx=liveIdx;
    }
    if(dIdx!==-1)displayList.splice(dIdx,1);
   }
   session._queuedMessagesWithImages?.delete?.(target);
   queued[bucket].splice(trackedIdx,1);
   session._emitQueueUpdate?.();
   queueChanged();
   return {removed:true,bucket,text:displayText(target),...(clientId?{clientUserMessageId:clientId}:{}),queuedMessages:queue()};
  }
  const total=queued.steering.length+queued.followUp.length;
  if(total===1&&typeof session.clearQueue==='function'&&(typeof session.pendingMessageCount!=='number'||session.pendingMessageCount===1)){
   const text=displayText(target);
   session.clearQueue();
   return {removed:true,bucket,text,...(clientId?{clientUserMessageId:clientId}:{}),queuedMessages:queue()};
  }
  return {removed:false,reason:'unsupported',queuedMessages:queue()};
 };
 for(const method of ['prompt','steer','followUp']){
  const original=agent[method].bind(agent);
  agent[method]=(input,...rest)=>{const id=submissionScope.getStore();if(id){for(const m of Array.isArray(input)?input:[input])if(m&&typeof m==='object'&&(m.role==='user'||(m.role==='custom'&&m.attribution==='user')))tags.set(m,id);}const result=original(input,...rest);if(method!=='prompt'&&input&&typeof input==='object'){const name=method==='steer'?'steering':'followUp';queueIds.set(input,queueIds.get(input)??crypto.randomUUID());queued[name].push(input);queueChanged();}return result;};
 }
 for(const [method,names] of [['clearSteeringQueue',['steering']],['clearFollowUpQueue',['followUp']],['clearAllQueues',['steering','followUp']],['reset',['steering','followUp']]])if(typeof agent[method]==='function'){const original=agent[method].bind(agent);agent[method]=(...args)=>{const result=original(...args);for(const name of names)queued[name]=[];queueChanged();return result;};}
 const unsubscribe=session.subscribe(event=>{
  const subId=event.message&&tags.get(event.message);
  const isAssistant=event.message?.role==='assistant';
  if(event.type==='message_start'){
   let changed=false;for(const name of ['steering','followUp']){const count=queued[name].length;queued[name]=queued[name].filter(message=>message!==event.message);changed=changed||count!==queued[name].length;}
   if(changed)queueChanged();
   if(subId)book.settle(subId,'accepted',{consumed:true});
   if(isAssistant){
    activeAssistantId=subId??assignId(event.message);
    const liveTail=session.messages?.at?.(-1);
    if(liveTail&&typeof liveTail==='object'&&liveTail.role==='assistant')liveIds.set(liveTail,activeAssistantId);
   }
  }
  let outEvent=event;
  if(opts.compactUpdates&&event.type==='message_update'&&event.assistantMessageEvent){
   const ame=event.assistantMessageEvent;const {partial,...rest}=ame;
   const tc=ame.type==='toolcall_start'?partial?.content?.[ame.contentIndex]:undefined;
   const msgId=(isAssistant?activeAssistantId:undefined)??assignId(event.message);
   if(isAssistant&&msgId&&!activeAssistantId)activeAssistantId=msgId;
   outEvent={type:'message_update',...(msgId?{_messageId:msgId}:{}),usage:event.message?.usage,assistantMessageEvent:tc?.type==='toolCall'?{...rest,id:tc.id,toolName:tc.name}:rest};
  }else if(event.message){
   let msgId;
   if(isAssistant&&activeAssistantId){
    msgId=activeAssistantId;
    liveIds.set(event.message,msgId);
   }else{
    msgId=subId??assignId(event.message);
   }
   const skill=skillMeta(event.message);
   outEvent={...event,message:{...event.message,...(msgId?{id:msgId}:{}),...(skill?{_skillBlock:skill}:{})},...(subId?{_submissionId:subId}:{})};
  }
  if((event.type==='message_end'&&isAssistant)||event.type==='agent_end'||event.type==='agent_settled'||event.type==='session_settled'){
   activeAssistantId=undefined;
  }
  emit(outEvent);after(event);
  if(subId&&event.type==='message_end')setImmediate(()=>{
   const entry=session.sessionManager.getEntries().find(e=>e.type==='message'&&e.message===event.message);
   if(entry)book.settle(subId,'accepted',{consumed:true,nativeEntryId:entry.id});
  });
 });
 return {unsubscribe,queue,removeQueued,canRemoveQueue:hasDirectQueueAccess,identity(message){const id=tags.get(message);return id?{clientUserMessageId:id}:{};},messages(){
  const entries=session.sessionManager.getEntries();const byEntry=new Map(Object.entries(book.entries).filter(([,r])=>r.nativeEntryId).map(([id,r])=>[r.nativeEntryId,id]));
  const entryByMessage=new Map();
  for(const e of entries){if(e?.type==='message'&&e.message&&!entryByMessage.has(e.message))entryByMessage.set(e.message,e);}
  return session.messages.map(message=>{
   let id=tags.get(message);
   if(!id){
    const isSummary=message?.role==='compactionSummary'||message?.role==='branchSummary';
    const entry=isSummary?findEntry(entries,message):entryByMessage.get(message);
    const stableSummaryId=isSummary?entry?.id:undefined;
    id=(entry&&byEntry.get(entry.id))??stableSummaryId??liveIds.get(message)??uniqueNaturalId(message)??entry?.id;
   }
   if(id){liveIds.set(message,id);claimedIds.add(id);}
   const skill=skillMeta(message);
   return (id||skill)?{...message,...(id?{id}:{}),...(skill?{_skillBlock:skill}:{})}:message;
  });
 }};
}

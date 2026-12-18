create table numbers (n int primary key);
insert into numbers with recursive s(n) as (select 0 union all select n+1 from s where n<999) select n from s;
insert into pm_collab_team select concat('P',n),concat('P',n),'INSPECTION','leader','lead-user',true,false,null,'2030-01-01',1,'admin',utc_timestamp(6) from numbers where n<10;
insert into pm_collab_grant_scope select id,1,'USER','lead-user','A','TEST','VIEW','2030-01-01',null from pm_collab_team;
insert into pm_collab_membership select concat('P',n%10),'AGENT',concat('worker',n),'WORKER',1,null from numbers where n<100;
insert into pm_collab_item(id,team_id,kind,line_code,env_code,window_from,window_to,checks_json,objective,priority,assignee_agent_id,reviewer_agent_id,status,review_state,original_due_at,due_at,version,created_by,created_at,updated_at)
select concat('item',b.n*1000+a.n),concat('P',a.n%10),'SPECIAL_INSPECTION','A','TEST','2026-12-16 00:00:00','2026-12-16 01:00:00','["A"]','demo','NORMAL',concat('worker',a.n%100),'leader','ACTIVE','NONE','2026-12-16 02:00:00','2026-12-16 02:00:00',1,'lead-user',utc_timestamp(6),utc_timestamp(6) from numbers a join numbers b where b.n<100;
insert into pm_collab_outbox(id,event_type,aggregate_id,aggregate_version,team_id,item_id,actor_ref,trace_id,payload,dedupe_key,available_at,created_at,delivered_at)
select concat(i.id,'-',n.n),'DUE_MISSED',i.id,n.n,i.team_id,i.id,'scheduler',i.id,'{}',sha2(concat(i.id,'-',n.n),256),utc_timestamp(6),utc_timestamp(6),if(n.n=0 and cast(substr(i.id,5) as unsigned)<1000,null,utc_timestamp(6)) from pm_collab_item i join numbers n where n.n<10;
select count(*) items from pm_collab_item;
select count(*) events,sum(delivered_at is null) pending from pm_collab_outbox;

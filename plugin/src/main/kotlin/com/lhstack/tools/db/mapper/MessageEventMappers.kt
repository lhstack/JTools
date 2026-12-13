package com.lhstack.tools.db.mapper

import com.baomidou.mybatisplus.core.mapper.BaseMapper
import com.lhstack.tools.db.entity.MessageAppendItemEntity
import com.lhstack.tools.db.entity.MessageAttachmentEntity
import com.lhstack.tools.db.entity.MessageEventEntity
import com.lhstack.tools.db.entity.ContextCompactionEntity
import com.lhstack.tools.db.entity.MessageProcessingTaskEntity
import com.lhstack.tools.db.entity.AgentEventEntity
import com.lhstack.tools.db.entity.CodingEnvironmentEntity
import org.apache.ibatis.annotations.Delete
import org.apache.ibatis.annotations.Param
import org.apache.ibatis.annotations.Select

interface MessageEventMapper : BaseMapper<MessageEventEntity> {
    @Delete(
        """
        delete from message_events
        where session_id=#{sessionId} and id=#{eventId}
          and ((event_type='task_failed' and status='failed') or (event_type='model_retry' and status='completed'))
          and exists (
            select 1 from message_processing_tasks t
            where t.session_id=message_events.session_id and t.turn_id=message_events.turn_id
              and t.status in ('completed','failed','cancelled')
          )
          and not exists (
            select 1 from message_processing_tasks t
            where t.session_id=message_events.session_id and t.turn_id=message_events.turn_id
              and t.status in ('pending','processing')
          )
          and not exists (select 1 from message_events child where child.parent_event_id=message_events.id)
        """
    )
    fun deleteDiagnosticEvent(@Param("sessionId") sessionId: Long, @Param("eventId") eventId: Long): Int

    @Select(
        """
        with
        normal_events as (
            select e.id, e.turn_id
            from message_events e
            where e.session_id=#{sessionId}
              and e.id > coalesce((select json_extract(config, '$.coding_compacted_through_event_id') from message_sessions where id=#{sessionId}), 0)
              and (#{currentTurnId,jdbcType=VARCHAR} is null or e.turn_id<>#{currentTurnId,jdbcType=VARCHAR})
              and e.parent_event_id is null
              and e.event_type in ('user_message','append_message','model_reply','runtime_delivery')
              and (
                  e.status in ('completed','failed','cancelled')
                  or (
                      e.event_type='model_reply'
                      and coalesce(
                          json_extract(e.context, '$.response'),
                          json_extract(e.context, '$.text'),
                          json_extract(e.context, '$.message.response'),
                          json_extract(e.context, '$.message.text'),
                          ''
                      ) <> ''
                  )
              )
        ),
        tool_pairs as (
            select c.id as order_id, c.turn_id
            from message_events c
            where c.session_id=#{sessionId}
              and c.id > coalesce((select json_extract(config, '$.coding_compacted_through_event_id') from message_sessions where id=#{sessionId}), 0)
              and (#{currentTurnId,jdbcType=VARCHAR} is null or c.turn_id<>#{currentTurnId,jdbcType=VARCHAR})
              and c.event_type='tool_call'
              and json_type(c.context, '$.arguments') = 'object'
              and coalesce(json_type(c.context, '$.raw_arguments'), 'null') = 'null'
              and c.parent_event_id is null
              and c.status in ('completed','failed','cancelled')
              and coalesce(json_extract(c.context, '$.extra.type'), '') <> 'subagent'
        ),
        retained_tools as (
            select turn_id, order_id
            from (
                select turn_id, order_id,
                       row_number() over (order by order_id desc) as rank
                from tool_pairs
            )
            where #{toolRetention} is null or rank<=#{toolRetention}
        ),
        layer1 as (
            select n.turn_id, n.id as order_id
            from normal_events n
            union all
            select r.turn_id, r.order_id
            from retained_tools r
        ),
        layer1_turns as (
            select turn_id, max(order_id) as order_id
            from layer1
            group by turn_id
        ),
        retained_turns as (
            select turn_id
            from (
                select turn_id,
                       row_number() over (order by order_id desc) as rank
                from layer1_turns
            )
            where #{maxRounds} is null or rank<=#{maxRounds}
        )
        select e.id,e.parent_event_id,e.session_id,e.turn_id,e.status,e.event_type,
               e.event_id,e.summary,e.context,e.revision,e.created_at,e.updated_at
        from layer1 l
        join retained_turns t on t.turn_id=l.turn_id
        join message_events e on e.id=l.order_id
        order by e.id
        """
    )
    fun selectContextHistoryEvents(
        @Param("sessionId") sessionId: Long,
        @Param("currentTurnId") currentTurnId: String?,
        @Param("maxRounds") maxRounds: Long?,
        @Param("toolRetention") toolRetention: Long?,
    ): List<MessageEventEntity>
}

interface MessageProcessingTaskMapper : BaseMapper<MessageProcessingTaskEntity>
interface MessageAppendItemMapper : BaseMapper<MessageAppendItemEntity>
interface MessageAttachmentMapper : BaseMapper<MessageAttachmentEntity>

interface ContextCompactionMapper : BaseMapper<ContextCompactionEntity>

interface CodingEnvironmentMapper : BaseMapper<CodingEnvironmentEntity>

interface AgentEventMapper : BaseMapper<AgentEventEntity>

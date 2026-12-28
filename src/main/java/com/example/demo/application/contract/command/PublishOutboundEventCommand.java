package com.example.demo.application.contract.command;

import com.example.demo.application.contract.event.OutboundEvent;

/**
 * <b>[Application Command] 發佈外部整合事件命令</b>
 * 
 * <pre>
 * 格式: Verb (Publish) + Noun (OutboundEvent) + Command
 * </pre>
 * 
 * @param <T> 內部攜帶的具體事件型別，必須實作 OutboundEvent 契約
 */
public record PublishOutboundEventCommand<T extends OutboundEvent>(String streamKey, T event, Integer maxLen) {
}
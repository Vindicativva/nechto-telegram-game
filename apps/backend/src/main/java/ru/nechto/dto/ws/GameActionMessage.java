package ru.nechto.dto.ws;

import java.util.List;

/** Данные команды игрового хода, передаваемой через STOMP. */
public class GameActionMessage {
    private String telegramId;
    private Integer cardId;
    private List<Integer> cardIds;
    private String targetTelegramId;
    private Integer targetCardId;
    private Boolean reveal;
    private String requestId;

    public String getTelegramId() { return telegramId; }
    public void setTelegramId(String telegramId) { this.telegramId = telegramId; }
    public Integer getCardId() { return cardId; }
    public void setCardId(Integer cardId) { this.cardId = cardId; }
    public List<Integer> getCardIds() { return cardIds; }
    public void setCardIds(List<Integer> cardIds) { this.cardIds = cardIds; }
    public String getTargetTelegramId() { return targetTelegramId; }
    public void setTargetTelegramId(String targetTelegramId) { this.targetTelegramId = targetTelegramId; }
    public Integer getTargetCardId() { return targetCardId; }
    public void setTargetCardId(Integer targetCardId) { this.targetCardId = targetCardId; }
    public Boolean getReveal() { return reveal; }
    public void setReveal(Boolean reveal) { this.reveal = reveal; }
    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }
}

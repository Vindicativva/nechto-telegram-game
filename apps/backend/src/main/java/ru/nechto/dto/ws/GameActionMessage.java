package ru.nechto.dto.ws;

/** Данные команды игрового хода, передаваемой через STOMP. */
public class GameActionMessage {
    private String telegramId;
    private Integer cardId;
    private String targetTelegramId;
    private Integer targetCardId;

    public String getTelegramId() { return telegramId; }
    public void setTelegramId(String telegramId) { this.telegramId = telegramId; }
    public Integer getCardId() { return cardId; }
    public void setCardId(Integer cardId) { this.cardId = cardId; }
    public String getTargetTelegramId() { return targetTelegramId; }
    public void setTargetTelegramId(String targetTelegramId) { this.targetTelegramId = targetTelegramId; }
    public Integer getTargetCardId() { return targetCardId; }
    public void setTargetCardId(Integer targetCardId) { this.targetCardId = targetCardId; }
}

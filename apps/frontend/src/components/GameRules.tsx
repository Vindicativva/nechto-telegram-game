import { useId, useRef } from 'react'

export function GameRules() {
  const dialog = useRef<HTMLDialogElement>(null)
  const headingId = useId()

  return (
    <>
      <button className="btn btn-ghost btn-small game-rules-open" type="button" onClick={() => dialog.current?.showModal()}>
        Правила и памятка
      </button>
      <dialog className="game-rules" ref={dialog} aria-labelledby={headingId}>
        <div className="game-section-heading">
          <h2 id={headingId}>Правила и памятка</h2>
          <form method="dialog">
            <button className="btn btn-ghost btn-small" type="submit">Закрыть</button>
          </form>
        </div>

        <h3>Три фазы хода</h3>
        <ol>
          <li><strong>Добор.</strong> Возьмите карту из колоды. Если это паника, сразу примените её эффект.</li>
          <li><strong>Розыгрыш или сброс.</strong> Сыграйте подходящую карту события или сбросьте карту.</li>
          <li><strong>Обмен.</strong> Предложите карту соседу по направлению хода, если между вами нет препятствия.</li>
        </ol>

        <h3>Типы карт</h3>
        <dl>
          <dt>Действия</dt><dd>Применяются в свой ход и меняют ситуацию за столом.</dd>
          <dt>Защита</dt><dd>Позволяет ответить на конкретный эффект или отказаться от обмена.</dd>
          <dt>Препятствия</dt><dd>Двери и карантин ограничивают действия и обмен.</dd>
          <dt>Роль и заражение</dt><dd>У «Нечто» своя особая карта. Полученная при обмене карта «Заражение!» может изменить роль.</dd>
          <dt>Паника</dt><dd>Срабатывает при обычном доборе в начале хода и сбрасывается после применения.</dd>
        </dl>
      </dialog>
    </>
  )
}

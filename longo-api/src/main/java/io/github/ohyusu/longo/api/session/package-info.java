/**
 * Session command and observation contracts shared by local and remote
 * consumers. A {@link io.github.ohyusu.longo.api.session.SessionHandle}
 * borrows access to an authority; closing the handle only releases local
 * resources. Commands retain a caller-selected key and return admission
 * receipts, not proof of execution or success.
 *
 * <p>Read a fixed {@link io.github.ohyusu.longo.api.session.SessionSnapshot},
 * then follow its cursors to observe commands, turns, interactions and
 * retained output. {@link io.github.ohyusu.longo.api.session.EventCursor}
 * preserves the original view and progress across successive pages.
 * A {@link io.github.ohyusu.longo.api.session.PageReadLimits} bounds local
 * receipt of the complete server page; it does not resize that page.
 * Current authority and disclosure checks remain with the session owner.</p>
 */
package io.github.ohyusu.longo.api.session;

export type SessionCatalogChannel = "active" | "archived" | "projects";

export interface SessionCatalogWriteTicket {
  readonly channel: SessionCatalogChannel;
  readonly generation: number;
}

/**
 * Bounds Renderer settlement order for independently refreshed catalog views.
 * The Java host still owns every catalog value; this fence only prevents an
 * older asynchronous read from painting after a newer read or mutation.
 */
export class SessionCatalogWriteFence {
  private readonly generations: Record<SessionCatalogChannel, number> = {
    active: 0,
    archived: 0,
    projects: 0,
  };

  begin(channel: SessionCatalogChannel): SessionCatalogWriteTicket {
    const generation = this.generations[channel] + 1;
    this.generations[channel] = generation;
    return { channel, generation };
  }

  capture(channel: SessionCatalogChannel): SessionCatalogWriteTicket {
    return { channel, generation: this.generations[channel] };
  }

  permits(ticket: SessionCatalogWriteTicket): boolean {
    return this.generations[ticket.channel] === ticket.generation;
  }

  permitsAppend(
    ticket: SessionCatalogWriteTicket,
    requestedCursor: string,
    currentCursor: string,
  ): boolean {
    return requestedCursor.length > 0
      && requestedCursor === currentCursor
      && this.permits(ticket);
  }
}

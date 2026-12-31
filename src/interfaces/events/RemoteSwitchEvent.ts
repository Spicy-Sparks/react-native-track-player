export interface RemoteSwitchEvent {
  /**
   * When Android had the skip, on SystemClock.uptimeMillis(). Handed back with the load that answers
   * it (Track `switchAt`, startPreparedTrack), it lets the player tell it from a newer one that JS
   * does not know of yet. Android only.
   */
  switchAt?: number;
}

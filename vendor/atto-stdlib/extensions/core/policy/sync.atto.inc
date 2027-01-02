
  // Java's older names for the same rules. New code uses the names above.
  pub fnc mutex_acquire_admissible(bool locked, bool closed,
                                   int waiting, int max_waiting): bool {
    return max_waiting >= 0 && mutex_take_admissible(locked, closed, waiting);
  }

  pub fnc mutex_queue_admissible(bool closed, int waiting, int max_waiting): bool {
    return mutex_enqueue_admissible(closed, waiting, max_waiting);
  }

  pub fnc rw_read_admissible(int readers, bool writer_held,
                             int queued_writers, int max_readers): bool {
    return read_take_admissible(readers, writer_held, queued_writers, max_readers);
  }

  pub fnc rw_write_admissible(int readers, bool writer_held): bool {
    return write_take_admissible(readers, writer_held);
  }

  pub fnc rw_release_read_admissible(int readers): bool { return readers > 0; }

  pub fnc semaphore_acquire_admissible(int available, int requested,
                                       int capacity, bool closed): bool {
    return sem_take_admissible(available, requested, capacity, closed);
  }

  pub fnc semaphore_release_admissible(int available, int released,
                                       int capacity, bool closed): bool {
    return sem_return_admissible(available, released, capacity, closed);
  }

  pub fnc barrier_is_last(int arrived, int parties, bool broken): bool {
    return barrier_last_arrival(arrived, parties, broken);
  }

  pub fnc generation_successor_admissible(int current, int next): bool {
    return next_epoch_admissible(current, next);
  }

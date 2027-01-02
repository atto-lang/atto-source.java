  // Real guest Task/Future bridge for the currently executed scalar subset.
  // Unlike a host shim, this creates a Task using Atto's own task expression.
  pub fnc run_int_task(int value): Future<int> { return task {
    let Future<int> child = task { return value; };
    return await child;
  }; }

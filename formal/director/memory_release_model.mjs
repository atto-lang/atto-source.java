// Independent reference only: local/aggregate accounting, not physical release.
for (let local0 = 0; local0 <= 64; local0++) {
  for (let total0 = 0; total0 <= 64; total0++) {
    for (let fail = 0; fail < 2; fail++) {
      let local = local0, total = total0, confirmed = 0, sticky = 0;
      let trace = '';
      for (let attempt = 0; attempt < 3; attempt++) {
        if (confirmed + sticky === 0) {
          if (fail || local > total) sticky = 1;
          else { total -= local; local = 0; confirmed = 1; }
        }
        if (confirmed + sticky !== 1 || (sticky ? local !== local0 || total !== total0 : local !== 0 || total !== total0 - local0)) throw new Error('conservation');
        trace += `${local},${total},${confirmed},${sticky};`;
      }
      console.log(trace);
    }
  }
}

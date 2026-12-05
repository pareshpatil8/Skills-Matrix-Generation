package com.smg.scoring;

/** Wilson score interval for a proportion at 95% confidence (PR-F058 uncertainty intervals). */
interface Wilson {
  double Z = 1.959963984540054;

  /** {low, high} for {@code successes} of {@code total}; the caller guarantees {@code 0 <= successes <= total} and {@code total > 0}. */
  static double[] interval(long successes, long total) {
    double p = (double) successes / total;
    double z2 = Z * Z / total;
    double centre = (p + z2 / 2) / (1 + z2);
    double half = Z * Math.sqrt(p * (1 - p) / total + z2 / (4 * total)) / (1 + z2);
    return new double[] {centre - half, centre + half}; // inside [0, 1] up to rounding
  }
}

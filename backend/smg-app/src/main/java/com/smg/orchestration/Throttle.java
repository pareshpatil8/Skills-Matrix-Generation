package com.smg.orchestration;

import java.lang.management.ManagementFactory;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Backpressure for the workers: over the CPU or heap limit means "do not claim" so the API stays responsive. */
@Component
public class Throttle {
  /** Both fractions are 0..1. */
  record Load(double cpu, double heap) {}

  public record State(boolean throttled, double cpu, double heap, double cpuMax, double heapMax) {}

  private final WorkerProperties props;
  private final Supplier<Load> probe;

  @Autowired
  Throttle(WorkerProperties props) {
    this(props, Throttle::sample);
  }

  Throttle(WorkerProperties props, Supplier<Load> probe) {
    this.props = props;
    this.probe = probe;
  }

  /** Samples now; the state recovers by itself as soon as both readings are back at or under their limits. */
  public State check() {
    Load load = probe.get();
    boolean over = load.cpu() > props.cpuMax() || load.heap() > props.heapMax();
    return new State(over, load.cpu(), load.heap(), props.cpuMax(), props.heapMax());
  }

  // getProcessCpuLoad is negative until the JVM has a first reading.
  static Load sample() {
    Runtime rt = Runtime.getRuntime();
    return new Load(
        Math.max(0, ManagementFactory.getPlatformMXBean(com.sun.management.OperatingSystemMXBean.class).getProcessCpuLoad()),
        (double) (rt.totalMemory() - rt.freeMemory()) / rt.maxMemory());
  }
}

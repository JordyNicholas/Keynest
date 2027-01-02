package dev.keynest.cli;

import java.nio.file.Path;

/** Refuses a file or folder that another ordinary account of this computer could change. {@link FileRights} does. */
interface RightsCheck {
  /**
   * @param what  the thing in a message, such as "the task file"
   * @param alone whether the folder that holds it must take no new files either, because a program loads what is beside it
   */
  void check(Path path, String what, boolean alone) throws RunFailure;

  /** Each look at the files starts afresh. */
  interface Look {
    RightsCheck now() throws RunFailure;
  }
}

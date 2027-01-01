package dev.keynest.cli;

/** One variable and the secret it gets. */
record Secret(String name, String value) {
  @Override
  public String toString() {
    return "Secret[" + name + "]";
  }
}

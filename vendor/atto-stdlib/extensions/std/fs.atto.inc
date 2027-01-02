  // Opaque, read-only line endpoint. The linked host unit validates grants.
  @NoCopy
  pub define class TextTail as
    val TextTailNativeHandle handle;
    constructor(rebind TextTailNativeHandle handle) { self.handle = take! handle; }
    pub initial_count(): int {
      throw! new Error("Text tail runtime unavailable");
      return 0;
    }
    pub initial_at(int index): String {
      throw! new Error("Text tail runtime unavailable");
      return "";
    }
    pub release_initial(mut self)(): void {
      throw! new Error("Text tail runtime unavailable");
    }
    pub close(mut self)(): Result<bool, IoError> {
      throw! new Error("Text tail runtime unavailable");
    }
  end

  pub fnc open_text_tail(String path, int window): Result<TextTail, IoError> {
    throw! new Error("Text tail runtime unavailable");
  }

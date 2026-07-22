**What & why**

**Checklist**
- [ ] `./gradlew :sweepwave:testDebugUnitTest` passes
- [ ] New pure logic has a JVM unit test
- [ ] No new dependencies in `:sweepwave` (coroutines is the only allowed one)
- [ ] Hot paths (render / tick) stay allocation-free and off the main thread
- [ ] Demo screenshot / recording attached for visual changes

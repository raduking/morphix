## Release Notes

`1.1.4`

- Added `Threads.safeJoin(Thread, Duration)` to join a thread with a timeout, with `InterruptedException` handling.
- Fixed `ReschedulingTask.enable()` to throw `IllegalStateException` after the task has been closed.
- Changed `ReschedulingTask.close()` to mark the task permanently closed before cleaning up resources.
- Changed `ReschedulingTask` to reconcile enabled state with the pending scheduled future after cancel or publish.
- Added `ReschedulingTask.isNotScheduled()` to report whether there is no pending scheduled execution.

---

`1.1.3`

- Added `ExtendedField.valueNotNull()` to check whether the field value is not `null`, usable as a predicate for `ExtendedFields.findAllNonStatic`.
- Added `JavaObjects.isArray(Object)` to check whether an object is an array, returning `false` for `null`.
- Added `JavaObjects.isNotArray(Object)` to check whether an object is not an array, returning `true` for `null`.
- Upgraded parent to `4.1.3`.

---

`1.1.2`

- Added `FieldPathParser` for JSON Path-style field path parsing and resolution (properties, indices, and map keys).
- Changed `Fields.Safe.getByPath` to resolve JSON Path-style expressions including array, list, and map selectors.
- Changed `Fields.Safe.getByPaths(Object, String)` to split alternate paths on commas outside bracket segments.
- Added `Fields.Unchecked.getByPath(Object, String)` for path lookup without argument validation.
- Added `Fields.Unchecked.getByPaths(Object, String)` for comma-separated path lookup without argument validation.
- Added `Fields.Unchecked.getByPaths(Object, String...)` for ordered path lookup without argument validation.
- Changed `Fields.IgnoreAccess.getByPaths(Object, String...)` to reject `null` arrays and skip `null` path entries.
- Changed `Fields.Safe.getByPaths(Object, String...)` to return `null` for `null` arrays and skip `null` path entries.
- Added `JavaObjects.getAt(Object, int)` to read a zero-based index from an array or list, returning `null` when the value cannot be read.
- Added `JavaArrays.safeGet(T[], int)` to return an array element at an index, or `null` when the array is `null` or the index is out of range.
- Added `Lists.safeGet(List, int)` to return a list element at an index, or `null` when the list is `null`, empty, or the index is out of range.

---

`1.1.1`

- Kept `Fields.IgnoreAccess.get(Object, String)` throwing `ReflectionException` for `null` input while using unchecked lookup for valid input.
- Changed `Fields.Unchecked.getOneDeclaredInHierarchy(Class, String)` to throw `NullPointerException` for a `null` class.
- Changed `Methods.Unchecked.getOneDeclaredInHierarchy(String, Class, Class...)` to throw `NullPointerException` for a `null` class.
- Fixed `Fields.Safe.getByPath(Object, String)` returning a field value for paths ending in a dot.
- Added `Fields.Unchecked.getOneDeclared(Class, String)` for direct field lookup without parameter validation.
- Added `Fields.Unchecked.getOneDeclaredInHierarchy(Class, String)` for direct field lookup throughout a class hierarchy.
- Added `Fields.Unchecked.getAllDeclared(Class)` for direct retrieval of a class's declared fields.
- Added `Fields.Unchecked.getAllDeclared(Class, Predicate)` for direct retrieval and filtering of declared fields.
- Added `Fields.Unchecked.filter(List, Predicate)` for direct filtering of a field list without parameter validation.
- Added `Fields.Unchecked.getAllDeclaredInHierarchy(Class)` for direct hierarchy field retrieval without parameter validation.
- Added `Fields.Unchecked.getAllDeclaredInHierarchy(Class, Predicate)` for direct filtered hierarchy field retrieval without parameter validation.
- Added `Fields.Unchecked.forEachMatching(Field[], Predicate, Consumer)` to pass matching declared fields to a consumer without allocating a result list.
- Added `Fields.Safe.getAllDeclared(Class)` for `null`-safe retrieval of a class's declared fields.
- Added `Fields.Safe.getAllDeclared(Object)` for `null`-safe retrieval of declared fields from an object's class.
- Added `Fields.Safe.getAllDeclared(Class, Predicate)` for `null`-safe retrieval and filtering of declared fields.
- Added `Fields.Safe.getAllDeclared(Object, Predicate)` for `null`-safe retrieval and filtering of declared fields from an object's class.
- Added `Fields.Safe.filter(List, Predicate)` for `null`-safe filtering of a field list.
- Added `Fields.Safe.getAllDeclaredInHierarchy(Class)` for `null`-safe hierarchy field retrieval.
- Added `Fields.Safe.getAllDeclaredInHierarchy(Class, Predicate)` for `null`-safe filtered hierarchy field retrieval.
- Added `Fields.Safe.getAllDeclaredInHierarchy(Object)` for `null`-safe hierarchy field retrieval from an object's class.
- Added `Fields.Safe.getAllDeclaredInHierarchy(Object, Predicate)` for `null`-safe filtered hierarchy field retrieval from an object's class.
- Added `Methods.Unchecked.getOneDeclared(String, Class, Class...)` for direct method lookup without parameter validation.
- Added `Methods.Unchecked.getOneDeclaredInHierarchy(String, Class, Class...)` for direct method lookup throughout a class hierarchy.
- Added `Methods.Unchecked.getAllDeclared(Class)` for direct retrieval of a class's declared methods.
- Added `Methods.Unchecked.getAllDeclared(Class, Predicate)` for direct retrieval and filtering of declared methods.
- Added `Methods.Unchecked.getAllDeclaredInHierarchy(Class)` for direct superclass-chain method retrieval without parameter validation.
- Added `Methods.Unchecked.getAllDeclaredInHierarchy(Class, Predicate)` for direct filtered superclass-chain method retrieval without parameter validation.
- Added `Methods.Unchecked.forEachMatching(Method[], Predicate, Consumer)` to pass matching declared methods to a consumer without allocating a result list.
- Added `Methods.Safe.getAllDeclared(Class)` for `null`-safe retrieval of a class's declared methods.
- Added `Methods.Safe.getAllDeclared(Class, Predicate)` for `null`-safe retrieval and filtering of declared methods.
- Added `Methods.Safe.getAllDeclaredInHierarchy(Class)` for `null`-safe superclass-chain method retrieval.
- Added `Methods.Safe.getAllDeclaredInHierarchy(Class, Predicate)` for `null`-safe filtered superclass-chain method retrieval.
- Changed `Methods.getAllDeclared(Class, Predicate)` to return matching methods in declaration order.
- Added `Classes.isArray(Class)` to check whether a class represents an array type.
- Added `Classes.isNotArray(Class)` to check whether a class does not represent an array type.
- Added `JavaArrays.EMPTY` as the shared empty `Object[]` instance.
- Changed `JavaArrays.toArray` to return `JavaArrays.EMPTY` for empty `Object[]` results and to copy reference arrays with a non-`Object` component type.
- Changed `JavaArrays.empty(Class)` to return `JavaArrays.EMPTY` for `Object.class` and to reject a primitive component type.
- Changed `AlwaysEmptyList.toArray()` to return `JavaArrays.EMPTY`.
- Changed `AlwaysEmptyList` to implement `equals` and `hashCode` consistent with other empty lists.
- Added `FastArrayList` as a resizable array-backed list optimized for bulk operations on arrays.

---

`1.1.0`

- Added `Reflection.requireNotNull(Object)` to throw `ReflectionException` when the reference is `null`.
- Added `Reflection.requireNotNull(Object, String)` to throw `ReflectionException` with the given message when the reference is `null`.
- Changed `Fields.Safe.getByPaths(Object, String)` to trim path segments after splitting on comma and ignore empty segments.
- Changed `Fields.Safe.getByPaths(Object, String...)` and `Fields.Safe.getByPath(Object, String)` to throw `ReflectionException` for a `null` path instead of returning `null`.
- Changed `Fields.Unsafe.set` to write final primitive fields with the same value conversions as non-final fields, and to reject a value that is not assignable to the field.
- Changed `Fields.IgnoreAccess.get(Object, Field)` and `Fields.IgnoreAccess.set(Object, Field)` to throw `ReflectionException` when the field is `null`.
- Added `MemberPredicates.notDeclaredIn(Class...)` to reject members declared by the given classes.
- Added `PrimitiveValues` for exact conversions between primitive types and their wrappers.
- Added `TheUnsafe.putPrimitive(Object, long, Class, Object)` to write a primitive value using the exact conversions of `PrimitiveValues`.
- Changed `Accumulator.getInformationList` to return an unmodifiable snapshot for safe concurrent iteration.
- Added protected `Accumulator.getLock` for synchronizing compound operations in derived accumulators.
- Added `Synchronized.with` for blocking lock-protected execution.
- Added `Synchronized.tryWith` for timeout-based lock-protected execution with fallback behavior.
- Changed `ResourceLeakReference.getAllocationSite` to return an unmodifiable list.
- Added `SerializableHolder` for serializable output-parameter values.
- Added `Iterables.isEmpty(Collection)` to check if a `Collection` is empty or `null`.
- Added `Iterables.isNotEmpty(Collection)` to check if a `Collection` is not empty.
- Added `NormalizedKeyLinkedHashMap` as a reusable base for maps with normalized string-key lookup.
- Changed `CaseInsensitiveLinkedHashMap` to use `NormalizedKeyLinkedHashMap` for normalized-key map behavior.
- Added `StackedContextHolder.isNotInitialized` to check if a thread stack was not initialized.
- Added `StackedContextHolder.isNotEmpty` to check if a thread stack is not empty.
- Changed `StackedContextHolder.getThreadStack` to protected `ThreadLocal<List>` storage; overrides can still use `Stack`.
- Changed `StackedContextHolder.getStack` to use `List` instead of `Stack`.
- Changed `StackedContextHolder.newStack` to return an `ArrayList` instead of a `Stack`.
- Added `StackedContextHolder.clearElement` to clear a manually set context.
- Changed `StackedContextHolder.clearElement(T)` to protected `removeElement(T)` for internal cleanup callbacks.
- Changed `StackedContextHolder.onCurrent(V, Supplier)` to propagate a valid `null` context element.
- Changed `StackedContextHolder.onCurrent(V, Runnable)` to propagate a valid `null` context element.
- Changed `StackedContextHolder.changeElement(T)` to do nothing when no context is active.
- Changed `Configuration.getGenericTypesMap` to return an unmodifiable view.
- Changed `Configuration.putGenericType` to throw when called on the default configuration instance.

---

`1.0.48`

- Added `CaseInsensitiveLinkedHashMap` as a linked hash map with case-insensitive string keys that preserve insertion order and original key casing.
- Upgraded parent to `4.1.2`.
- Upgraded `jacoco-maven-plugin` to `0.8.16`.
- Upgraded Eclipse JDT to `3.47.0`.
- Upgraded `code-format` to `1.1.0`.
- Upgraded `spotless-maven-plugin` to `3.10.4`.
- Upgraded `pitest-maven` to `1.30.1`.
- Upgraded `central-publishing-maven-plugin` to `0.12.0`.

---

`1.0.47`

- Added `Functions` class with utility methods for functions.
- Added `Functions.returnTrue` to always return `true`.
- Added `Functions.returnFalse` to always return `false`.
- Added `Functions.returnNull` to always return `null`.
- Added `TypeHolder` to hold a reflected type, either a `Class` or a captured generic type.
- Added `TypeHolder.NONE` as the type holder that has no type set.
- Added `TypeHolder.safe(TypeHolder)` to return the given type holder or `TypeHolder.NONE` when it is `null`.
- Added `ClassHidingClassLoader` to hide selected classes and load selected classes from its parent class path, so tests can simulate an optional dependency being absent.
- Added `Classes.getOneInHierarchy(Class, Predicate)` to return the first class in the class hierarchy, starting from the given class, that matches the given predicate.
- Added `Classes.getOneInHierarchy(Object, Predicate)` to return the first class in the class hierarchy of the object's class that matches the given predicate.
- Added `Classes.getOneInHierarchy(Class, String)` to return the first class in the class hierarchy whose canonical name equals the given canonical name.
- Added `Classes.Safe.getOneInHierarchy(Class, Predicate)` to return the first class in the class hierarchy that matches the given predicate, `null` otherwise.
- Added `Classes.Safe.getOneInHierarchy(Object, Predicate)` to return the first class in the class hierarchy of the object's class and given predicate, `null` otherwise.
- Added `Classes.Safe.getOneInHierarchy(Class, String)` to return the first class in the class hierarchy given the canonical name to search for, `null` otherwise.

---

`1.0.46`

- Changed the build, now fails fast at the `validate` phase, when Maven is running on any JDK other than 21.
- Fixed `ExtendedFields.findAllNonStatic` attaching the getter declared in the most general class instead of the most derived one when a getter is overridden.
- Fixed `ExtendedFields.findAllNonStatic` picking synthetic methods, such as bridge methods, which would drop the annotations of the real getter declaration.
- Fixed `ExtendedFields.findAllNonStatic` returning `static` getters as instance properties.
- Added `Annotations.getInHierarchy(Method, Class)` to read an annotation from the nearest declaration of a method, in its class and interface hierarchy.
- Added `Interfaces.getAll(Class)` to return all the interfaces implemented directly or indirectly by a class.
- Added `Classes.getCanonicalName(Class)` to return the canonical name of a class, `null` if the class is `null`.
- Added `Classes.getCanonicalName(Object)` to return the canonical name of the object's class, or of the object itself when it is a `Class`.
- Added `Classes.getCanonicalName(Method, Object)` to return the class name used in error messages when invoking a method.
- Added `Classes.Safe.getCanonicalName(Class)` to return the canonical name of a class, `null` if the class is `null`.
- Added `Classes.Safe.getCanonicalName(Object)` to return the canonical name of the object's class, or of the object itself when it is a `Class`.
- Added `Classes.Safe.getCanonicalName(Method, Object)` to return the class name used in error messages when invoking a method.
- Fixed `Fields.Safe.getByPath` throwing a `ReflectionException` instead of returning `null` for a missing single segment path.
- Changed `Fields.Safe.getByPath` to read the field directly instead of going through its getter, for paths with any number of segments.
- Changed `Methods.getGenericReturnType(Method, int)` to throw a `ReflectionException` for a negative index instead of an `ArrayIndexOutOfBoundsException`.
- Changed `Methods.getGenericReturnType(Method, int)` to throw a `ReflectionException` for a `null` method instead of a `NullPointerException`.
- Changed `Methods.getGenericReturnClass(Method, int)` to throw a `ReflectionException` for a `null` method instead of a `NullPointerException`.
- Changed `Methods.Safe.getGenericReturnType(Method, int)` to return `null` for a negative index or `null` method.
- Added `Lists.mutableListOf` to create a mutable list, as the counterpart of the immutable `List.of`.
- Changed `Methods.getFunctionalInterfaceMethod(Class)` to throw a `ReflectionException` for a `null` class.
- Changed `Methods.Safe.getOneDeclaredInHierarchy` to return `null` for a `null` class or method name.
- Changed the return types of the `Fields` collection retrieval methods to be mutable lists.
- Changed the return types of the `Methods` collection retrieval methods and the semantics of `Methods.IgnoreAccess.invokeWithAnnotation` to be more consistent.
- Fixed `@Src` being ignored when placed on a super class or interface getter that is overridden without it.
- Upgraded parent to `4.1.1`.
- Upgraded `spotless-maven-plugin` to `3.10.3`.
- Upgraded `pitest-maven` to `1.30.0`.

---

`1.0.45`

- Added `LibraryVersion` to encapsulate reading, comparing, and verifying a library's runtime version (via `Package.getImplementationVersion()` of an anchor class).
- Added `JavaArrays.empty(Class)` utility method that returns an empty array of the given component type.

---

`1.0.44`

- Added `Throwables.find(Throwable, Class)` to return the first throwable in a cause chain matching a given type.
- Added `TypedArgument` record to describe an argument together with its type.
- Added `TypedArgument.of(Class<?>, Object)` factory method.
- Added `TypedArguments` record to describe a set of typed arguments for a reflective invocation.
- Added `TypedArguments.of(TypedArgument...)` and `TypedArguments.of(Class<?>, Object)` factory methods.
- Added `TypedArguments.types()`, `TypedArguments.values()`, `TypedArguments.isEmpty()` and `TypedArguments.size()`.
- Added `Libraries.instance(TypedArguments, Supplier<T>, OptionalLibrary<? extends T>...)` to initialize a library instance using typed arguments.

---

`1.0.43`

- Added `AsyncRetry` for asynchronous retry with a fluent policy builder.
- Added `AsyncRetry.until(Supplier<CompletableFuture>, ...)` asynchronous overloads.
- Added `AsyncRetry.AsyncFluentRetry` nested builder with `stopWhen`, `consumeBeforeWait`, `doBeforeWait`, `accumulateWith`, and `on`.
- Added `AsyncWait` for non-blocking wait strategies that complete a `CompletableFuture` once the wait is over.
- Added `AsyncWaitTimeout` for timeout-based asynchronous waits with configurable delay strategy and executor.
- Added `AsyncWaitCounter` for count-based asynchronous waits with configurable delay strategy and executor.
- Added `AsyncAccumulator` as an async-aware wrapper around an `Accumulator` that feeds the asynchronous outcome through the wrapped accumulator.
- Added `CompletableFutures` utility with `invoke` to invoke supplier and convert synchronous supplier exceptions into a failed future.
- Added `Throwables.unwrap(Throwable, Class<? extends Throwable>)` to peel a throwable type off a cause chain with cycle detection.
- Added `Threads.sharedVirtualThreadPerTaskExecutor()` for a shared virtual thread per task executor service.
- Added `Threads.newShutdownThread` to create a thread that shuts down the given executor when runs.
- Upgraded `spotless-maven-plugin` to `3.10.0`.
- Upgraded `pitest-maven` to `1.25.9`.

---

`1.0.42`

- Added `Threads.execute(List<? extends Runnable>, int, Duration, ExecutionType)` for rate-limited runnable execution by execution type.
- Added `Threads.execute(List<? extends Runnable>, int, Duration, Executor)` for rate-limited runnable execution by executor.
- Added `Threads.executeThrottled(List<? extends Runnable>, int, Duration, ExecutionType)` as an alias for the execution-type overload.
- Added `Threads.executeThrottled(List<? extends Runnable>, int, Duration, Executor)` as an alias for the executor overload.

---

`1.0.41`

- Added `Throwables` utility class for `Throwable` related helper methods.
- Added `Throwables.anyMatch(Throwable, Predicate<? super Throwable>)` to match any throwable in a cause chain with cycle detection.
- Added `Throwables.anyMatch(Throwable, Class<? extends Throwable>)` to match any throwable in a cause chain by type.
- Added `Throwables.hasCause(Throwable, Predicate<? super Throwable>)` to check if a throwable has any cause matching a predicate.
- Added `Throwables.hasCause(Throwable, Class<? extends Throwable>)` to check if a throwable has a matching cause type.
- Added `Throwables.hasDirectCause(Throwable, Class<? extends Throwable>)` to check if a throwable has a direct cause of a given type.
- Added `Throwables.isOrHasCause(Throwable, Predicate<? super Throwable>)` to check if a throwable or any of its causes matches a predicate.
- Added `Throwables.isOrHasCause(Throwable, Class<? extends Throwable>)` to check if a throwable or any of its causes matches a type.
- Upgraded `central-publishing-maven-plugin` to `0.11.0`.
- Upgraded `spotless-maven-plugin` to `3.8.0`.
- Upgraded `pitest-maven` to `1.25.7`.
- Upgraded `jacoco-maven-plugin` to `0.8.15`.

---

`1.0.40`

- Changed `ReschedulingTask` to use a generated default name when none is provided.
- Changed `ReschedulingTask` to use a managed default scheduler when none is provided.
- Added `LoggerAdapter.logIfEnabled` for guarded logging.
- Changed `LoggerAdapter` default convenience methods (`trace`, `debug`, `info`, `warn`, `error`) to consistently use guarded logging via `logIfEnabled`.
- Added `Copyable` interface for explicit copy support.
- Changed `Wait` to extend `Copyable<Wait>`.
- Changed `DelayStrategy` to extend `Copyable<DelayStrategy>`.
- Added `DelayStrategy.copy` default implementation.
- Changed `DelayStrategy` attempt indexing semantics to be 0-based.
- Added `FixedDelayStrategy.copy` implementation.
- Added `ExponentialDelayStrategy.copy` implementation.
- Added `WaitCounter.of(int, DelayStrategy)` overload.
- Changed `WaitCounter` to use `DelayStrategy` for interval and time unit resolution.

---

`1.0.39`

- Added `Iterables.isEmpty` to check if an `Iterable` is empty.
- Added `Iterables.isNotEmpty` to check if an `Iterable` is not empty.
- Added `Maps.replace(Map, Predicate, Function)` to return a map with values replaced for matching keys.
- Added `Maps.replace(Map, Predicate, Supplier)` to return a map with supplied values replaced for matching keys.

---

`1.0.38`

- Added `DelayStrategy` interface for retry delay calculation with default conversion helpers.
- Added `DelayStrategy.Default` namespace with default delay time unit constant.
- Added `delay.FixedDelayStrategy` implementation for constant retry delays.
- Added `delay.ExponentialDelayStrategy` implementation for exponential retry delays with max cap.
- Changed `WaitTimeout` to use `DelayStrategy` instead of fixed interval fields.
- Added `Temporals.toLong` to convert a `Duration` to the specified `TimeUnit`.

---

`1.0.37`

- Changed `JavaArrays.isEmpty` method parameter from `Object[]` to `T[]` generic type argument.
- Changed `JavaArrays.isNotEmpty` method parameter from `Object[]` to `T[]` generic type argument.
- Changed `ReschedulingTask.Default.TERMINATION_TIMEOUT` to `Duration.ZERO` so that application shutdown is not affected.

---

`1.0.36`

- Added `JavaModifier.isPresentOn` method to check if a modifier is present on a member.
- Added `JavaModifier.isNotPresentOn` method which is the inverse of `JavaModifier.isPresentOn`.
- Changed `JavaModifier` to implement `Predicate`.
- Added `Methods.IgnoreAccess.invokeStatic` to invoke static methods with static check.
- Changed `ReschedulingTask` to not try to cancel finishing tasks anymore resulting in faster executions.
- Added `Holder.set` as an alias for `Holder.setValue`.
- Added `Holder.get` as an alias for `Holder.getValue`.
- Added `LoggerAdapter.isEnabled(LoggingLevel)` to check if the logger can log for a specific level.
- Added `LoggerAdapter.isDisabled(LoggingLevel)` which returns not `LoggerAdapter.isEnabled`.
- Changed `OptionalLibrary.getSpecificClass` to be an alias for `OptionalLibrary.getFacadeClass` this being the main method now.
- Changed `OptionalLibrary.getSpecificInstance` to be an alias for `OptionalLibrary.getFacadeInstance` this being the main method now.
- Added `Fields.Safe.getOneDeclared` and now `Fields.getOneDeclared` delegates to it.
- Added `Fields.Safe.getOneDeclaredInHierarchy` and now `Fields.getOneDeclaredInHierarchy` delegates to it.
- Added missing `Fields.IgnoreAccess.setStatic` overloads to pair with `Fields.IgnoreAccess.getStatic` overloads.
- Added `Classes.isPresent` to check if a class is present in the class path.
- Added `Classes.getOne(Class, String)` to return a class which has a name built from the given class and the given prefix.
- Added `MemberAccessor.on` utility methods to wrap an execution with member access.
- Added `Fields.Unchecked` name space interface for no validation versions for `Fields.IgnoreAccess` methods.
- Added `Methods.Unchecked` name space interface for no validation versions for `Methods.IgnoreAccess` methods.

---

`1.0.35`

- Added `Classes.isAssignableFrom` similar to the Java one but this one checks for primitive assignment too.
- Added `Constructors.findOneMatching` method to find a matching constructor given a list of parameter types.
- Added `Constructors.findAllMatching` method to find all matching constructors given a list of parameter types.
- Added `Constructors.matches` to check if a constructor matches the provided parameters.

---

`1.0.34`

- Changed leak detection to default to `LeakDetectionLevel.DISABLED` instead of `LeakDetectionLevel.SIMPLE` so that leak detection can be opted in.
- Changed `ResourceLeakDetector` to not instantiate a `Cleaner` when one is not needed (leak detection is disabled).
- Added `Fields.IgnoreAccess.getStatic(Class, Field)` method to return the given static field value.
- Added `Fields.Safe.get` that returns `null` instead of throwing exceptions when field is missing or not accessible.
- Added `Fields.Safe.getStatic` that returns `null` instead of throwing exceptions when field is missing or not accessible.
- Added `Fields.Safe.getByPath` to return a field by its path or `null` if not found.
- Added `Fields.Safe.getByPaths` to return a field by the given paths or `null` if not found.
- Added `MemberAccessor.isAccessible` to check if a member is accessible.
- Added `MemberAccessor.setAccessible(boolean)` to set the access for the managed member.
- Added `MemberAccessor.setAccessible(Object, boolean)` static method to set the access for a member.
- Upgraded `pitest-maven` to `1.23.1`.
- Upgraded parent to `4.0.6`.

---

`1.0.33`

- Added `JavaObjects.isNotEmpty` which returns true if the given object is not empty (opposite of `JavaObjects.isEmpty`).
- Added `JavaObjects.notEquals` which returns true if the given objects are not equal (opposite of `Objects.equals`).
- Added `LeakDetectionLevel.modifyGlobal` method to change the global leak detection level.
- Added `ExecutionWrappers.time` with configurable logging level. 
- Added `LoggerAdapter.LoggingLevel.toJulLevel` to convert a `LoggingLevel` to JUL `Level`.
- Moved `JulLoggerAdapter` class from tests to `*.lang.logging` package for easy logging without bothering with logging frameworks.
- Moved `OneLineFormatter` class from tests to `*.lang.logging` package to configure JUL logging to be similar to SLF4J.
- Added `Logging` utility class with constants and methods for common logging features.
- Changed logging indent to use tab character (`\t`) instead of 2 spaces.

---

`1.0.32`

- Added `ExecutionWrapper` to `ReschedulingTask`.
- Added `ExecutionWrappers` utility class which provides basic wrappers.
- Added `ExecutionWrappers.log` wrapper which logs a start and an end message for the executed task.
- Added `ExecutionWrappers.time` which times and logs the execution time for the executed task.

---

`1.0.31`

- Changed all `ExecutorService` parameters in `Threads` class to `Executor` for better flexibility.
- Changed `Methods.IgnoreAccess.invoke` to delegate to `Methods.invoke` with `MemberAccessor`.

---

`1.0.30`

- Added `Enums.valueOf(Class, String, Supplier)` which returns the default value supplied if the string cannot be transformed to the enum.
- Added `ExecutionWrapper` functional interface which adds AOP like decorating functionality but without annotations.
- Added `Wait.until` convenience methods for waiting for a specific condition to become true.
- Added `Threads.waitUntil` convenience methods for waiting for a specific condition to become true which all delegate to `Wait.until`.
- Added `LoggingFunction` functional interface to be able to pass logging functions for logging purposes.
- Added `LoggingAdapter` as a minimal logging abstraction that can be implemented for any existing logging framework.
- Added `Retry.noRetry` method which returns `Retry.NO_RETRY`.
- Added `ReschedulingTask` class that abstracts a task being rescheduled by a given delay and guarantees no overlap. 

---

`1.0.29`

- Fixed `ConcurrentThreadLRUCache` eviction method to acquire lock always.

---

`1.0.28`

- Added `ScopedResource.closeIfManaged(AutoClosable)` to be able to provide a custom `close` function.
- Added `ScopedResource.get` as an alias for `ScopedResource.unwrap`.
- Added `ScopedResource.derive` to create child scoped resources with the same management/ownership as the parent.
- Added `ExceptionThrowingFunction` similar to `ThrowingFunction` throwing `Exception` instead of `Throwable`.
- Moved `Pair` from `apiphany` to `morphix`.
- Moved `Holder` from `apiphany` to `morphix`.
- Added `OptionalLibrary` class to describe a library support (moved and renamed from `org.apiphany.lang.LibraryDescriptor`).
- Added `Libraries` utility interface to create the proper instance for the available library in the classpath (from apiphany `LibraryInitializer`).

---

`1.0.27`

- Changed `Threads.waitUntil` methods to return true if the condition was met, false if timeout reached.
- Moved `lang.accumulator` package from `apiphany` to `morphix`.
- Moved `lang.collections` package from `apiphany` to `morphix`.
- Moved `lang.retry` package from `apiphany` to `morphix`.
- Moved `Temporals` class from `apiphany` to `morphix`.
- Added `ResourceLeakTracker.isClosed` to check if the resource leak tracker is closed.
- Added support for leak message hints to `ResourceLeakDetector`.
- Added resource leak tracking to `ScopedResource`.
- Removed `org.morphix.*` classes from resource leak call site frames since they are useless.

---

`1.0.26`

- Updated `Case.capitalize` to use `Locale.ROOT`.
- Added `Case.capitalize(String, Locale)` to be able to capitalize a word with the given `Locale`.
- Added `Cache` interface to allow for cache implementations.
- Added `LRUCache` interface which extends the `Cache` interface to allow for least recently used (LRU) cache implementations.
- Added `StrictLRUCache` as a LRU cache implementation with O(1) operations, this implementation is not thread safe.
- Added `ConcurrentStrictLRUCache` as a thread safe strict LRU cache.
- Upgraded `pitest-maven` to `1.23.0`.
- Upgraded `properties-maven-plugin` to `1.3.0`.
- Upgraded parent to `4.0.5`.
- Added `org.morphix.lang.leak` package which adds a resource leak detection framework.
- Added `LeakDetectionLevel` enumeration to configure leak detection via the system property named `morphix.leak.detection.level`.
- Added `ResourceLeakDetector` class with resource leak detection via `ResourceLeakTracker`.
- Added `ResourceLeakTracker` class to track leaks for a resource.
- Added `ResourceLeakReporter` interface that defines leak reporting.
- Added `ResourceLeakLogger` class that implements `ResourceLeakReporter` using JUL (java.util.logging).
- Moved `Lifecycle` from `apiphany` here since it's general purpose.
- Moved `ScopedResource` from `apiphany` here since it's general purpose.
- Added `ScopedResource.close` since it now implements `AutoCloseable`.
- Added `Threads.isCurrentInterrupted` to check if the current thread is interrupted.
- Added `Threads.waitUntil` methods to be able to wait for a condition to be true.
 
---

`1.0.25`

- Added `ThrowingUnaryOperator` similar to `ThrowingFunction`.
- Added `Ids` class with utility methods to generate, convert, transform `UUID`s to/from `BigInteger`s.
- Added `Ids.UUIDStyle` to specify the `UUID` style, currently `NO_DASHES`, `UPPERCASE` and `LOWERCASE`.
- Upgraded parent to `4.0.3`.
- Upgraded `central-publishing-maven-plugin` to `0.10.0`.
- Upgraded `spotless-maven-plugin` to `3.3.0`.
- Upgraded `pitest-maven` to `1.22.1`.
- Upgraded JUnit to `6.0.3`.

---

`1.0.24`

- Added `Suppliers.safeGet(Supplier, Supplier)` static method to safely get the supplied value or return a default value.
- Added `Suppliers.safeGet(Supplier)` static method to safely get the supplied value or return `null`.
- Added `MapConversions.toPropertiesMap(Object, SimpleConverter)` with property name conversion to be able to convert to snake case for example.
- Added property name converter to the `PropertyConversionEngine`.
- Added `PropertyConversionEngine.getPropertyNameConverter` to retrieve the property name converter.
- Added `PropertyConversionEngine.getDefaultPropertyNameConverter` to retrieve the default property name converter.
- Added `Case` enum with string converters between different cases `LOWER_CAMEL`, `SNAKE`, `KEBAB`, etc.

---

`1.0.23`

- Renamed `FieldHandlerResult.SKIP` to `SKIPPED`.
- Renamed `FieldHandlerResult.BREAK` to `HANDLED`.
- Added `FieldHandlerContext` to transmit information between field handlers.
- Added `Methods.getAllDeclared(Class, Predicate)` to return all declared methods for a given class with a given predicate.
- Added `StackedContextHolder` abstract class with a thread local stack that provides the appropriate context even in recursive calls.
- Added `ThreadContextException` exception for thread context errors.
- Renamed `HandleMethods` to `Handles`.

---

`1.0.22`

- Renamed `AnyFromMap` field handler to `MapToAny`.
- Added map conversions as part of converter handler chain so that map conversions can be done by default.
- Added `MapConversions.toPropertiesMap(Object)` method that deep converts an object to a map of field names and values with support for cyclic references.
- Renamed `Configuration.defaultConfiguration` to `Configuration.defaults`.
- Added `ConversionContext` to track cyclic references during conversions.
- Renamed `MethodType.getPredicate` to `MethodType.predicate`.
- Renamed `ConversionStrategy` to `FieldFinderStrategy` to better suit its intent.
- Renamed all finder strategies, they were/are meant as internal classes they all implement `ConversionStrategy`.
- Added strategy based implementation to `MapConversions.toPropertiesMap`.
- Added `ExtendedFields` interface with utility methods for `ExtendedField`.
- Moved `FieldFinderStrategy.findFields` to `ExtendedFields.findAllNonStatic`.
- Added `Optional` fields support to object converter.
- Added `MethodPredicates.hasSignature` as an alias for `isMethodWith`.
- Added `FieldPredicates` utility class for `Field` related predicates.

---

`1.0.21`

- Added `JavaArrays` utility interface with utility methods for Java arrays.
- Added `Nullables.whenNotNull` alias methods to all `Nullables.apply` methods.
- Added `Fields.getAllDeclared(Object)` so that the caller doesn't need to call `getClass` everywhere.
- Added `Fields.getAllDeclared(Class, Predicate)` to return all fields from a class matching a predicate.
- Added `Fields.getAllDeclared(Object, Predicate)` to return all fields from an object matching a predicate.
- Added `Fields.getAllDeclaredInHierarchy(Object, Predicate)` so that the caller doesn't need to call `getClass` everywhere.
- Added `ExtendedField.getAnnotation` to return the annotation from an extended field.
- Added `ToStringFunction` for generalizing the `Object.toString`.
- Upgraded to JUnit 6 (version `6.0.2`).
- Upgraded parent to `4.0.2`.

---

`1.0.20`

- Added `Constructors.Safe` name space interface for methods that return `null` instead of throwing exceptions.
- Added `Constructors.Safe.getDefault` to return the default constructor if it is declared, `null` otherwise.
- Added `Constructors.Safe.getDeclared` to return a declared constructor if it is declared, `null` otherwise.

---

`1.0.19`

- Upgraded formatter version to `4.38`.
- Upgraded `spotless-maven-plugin` to `3.1.0`.
- Upgraded `org.eclipse.jdt/org.eclipse.jdt.core` to `3.44.0`.
- Added `code-format` version `1.0.0` as the source for Java formatter file `java-code-style.xml`.
- Added `Nullables.nonNullOrThrow` to throw the supplied `Throwable` instead of using `nonNullOrDefault`.
- Added `Predicates.alwaysFalse` to return a predicate that is always false.
- Added `Predicates.rejectAll` to return a predicate that is always false (alias to `alwaysFalse`).
- Added `Predicates.acceptAll` to return a predicate that is always true (alias to `alwaysTrue`).
- Added `Suppliers` class with utility methods for suppliers.
- Added `Suppliers.supplyTrue` to always supply `true`.
- Added `Suppliers.supplyFalse` to always supply `false`.
- Added `Suppliers.supplyNull` to always return `null`.
- Added `Suppliers.supplyNull(Runnable)` which returns a supplier that runs the runnable and then returns `null`.
- Added `Suppliers.compose(Runnable, Supplier)` which returns a supplier that runs the runnable and the returns the supplied value by the given supplier.
- Added `IntPredicates.alwaysTrue` to return a predicate that is always false.
- Added `IntPredicates.alwaysFalse` to return a predicate that is always false.
- Added `IntPredicates.rejectAll` to return a predicate that is always false (alias to `alwaysFalse`).
- Added `IntPredicates.acceptAll` to return a predicate that is always true (alias to `alwaysTrue`).
- Added internal lambda constants for all these methods so that Java doesn't create instances for each occurrence.

---

`1.0.18`

- Moved `PutFunction` to `lang.function` package.
- Added `PutFunction.of` factory method.
- Added `PutFunction.compose` to compose two map put functions.
- Added `PutFunction.ifNotNullValue` to return a put function that only performs the `put` if the value provided is not `null`.
- Added `PutFunction.ifNotNullKey` to return a put function that only performs the `put` if the key provided is not `null`.
- Added `PutFunction.ifNotNullKeyAndValue` to return a put function that only performs the `put` if the key and value provided is not `null`.
- Changed `SimpleConverter` to extend `Function`.
- Changed `ConverterFunction` to extend `BiConsumer`.
- Fixed `ArrayConversionPipeline.to(Object[])` to properly convert when the destination array is smaller than the source array.
- Added `ArrayConversionPipeline.toArray(IntFunction)` to match Java collections style.

---

`1.0.17`

- Upgraded parent to `3.5.8`.
- Added `GenericType.Arguments` helper interface to build the generic type arguments.
- Added `GenericType.getGenericParameterType(ParameterizedType, int)` with `ParameterizedType` as the first parameter.
- Added `GenericType.getGenericParameterType(ParameterizedType, String, int)` with `String` as the second as the type name.
- Added `Messages` class with utility methods for lightweight message interpolation for diagnostics and exceptions.
- Added `Messages.message` method which replaces each `{}` placeholder in the template with the corresponding argument.
- Added `ReflectionException` constructors with template messages using the `Messages.message` method internally.
- Added `MapConversions.convertToMap` static method for a simple conversion of an object to a map.
- Added `PutFunction` functional interface to be able to pass `Map::put` method references.

---

`1.0.16`

- Added `GenericClass.of` method without parameters to allow instantiation without a type set (`null` type).

---

`1.0.15`

- Added class file version test to ensure correct class files are built.
- Added `JavaClassFile` interface for class files utility methods (it's not named `ClassFile` so it does not clash with the Java 25 class with the same name).
- Added `JavaClassFile.Version` record which represents a class file version.
- Moved and renamed `Classes.CLASS_FILE_EXTENSION` constant to `JavaClassFile.EXTENSION`.
- Added `maven-properties-plugin` to `pom.xml` to output all Maven properties to `target/maven.properties`.
- Added `Methods.getOneDeclared` which just delegates to `Methods.Safe.getOneDeclared`.
- Added `Methods.invoke` to invoke accessible methods contrary to `Methods.IgnoreAccess.invoke`.
- Fixed `GenericClass` accepting non generic classes as generic type arguments.
- Renamed `Constructors.getDefaultConstructor` to `Constructors.getDefault`.
- Renamed `Constructors.getDeclaredConstructor` to `Constructors.getDeclared`.

---

`1.0.14`

- Added `Annotations` utility class to handle annotations.
- Added `Annotations.overrideValue` to override an annotations' value at runtime.
- Changed `Methods.getOneDeclaredInHierarchy` to return `null` instead of throwing an exception when the method is not found.
- Added `Classes.Scan` name space class for class finder methods.
- Added `Classes.Scan.findInPackage` method to find classes in a given package.
- Added `Classes.Scan.findInDirectory` method to find classes in a given directory.
- Added `Classes.Scan.findWithAnyAnnotation` methods to find classes with a given set of annotations.

---

`1.0.13`

- Changed `Nullables.nonNullList` to return an unmodifiable list.
- Added `Methods.getAllDeclared` that returns a `List` with all declared methods in a given class.
- Added `Methods.Complete` name-space interface for utility methods that return all methods including interface methods.
- Added `Methods.Complete.getAllDeclaredInHierarchy(Class)` method that returns all methods including interfaces.
- Added `Methods.Complete.getAllDeclaredInHierarchy(Class, Set)` method that returns all methods including interfaces that can exclude classes/interfaces.
- Added `Classes.mutableSetOf` method to create a mutable set of classes.

---

`1.0.12`

- Fixed wrong order for `Methods.getAllDeclaredInHierarchy(Class, Predicate)`.
- Changed `Comparables` constructor to throw `UnsupportedOperationException` to prevent instantiation.
- Upgraded `pitest-maven` to `1.22.0`.
- Upgraded `jacoco-maven-plugin` to `0.8.14`.
- Upgraded `maven-gpg-plugin` to `3.2.8`.
- Upgraded `central-publishing-maven-plugin` to `0.9.0`.
- Moved `Reflection.findSubclass` method to `Classes`.
- Added `Serializable` to `ObjectConverter` to allow serialization of converters.
- Added `Nullables.Chain.thenNotNull` to chain `null` checks.

---

`1.0.11`

- Added `Methods.getCallerMethodName` without a supplier to get the caller method name.

---

`1.0.10`

- Added `Fields.getOneDeclared` to retrieve a declared field in a given class.
- Added `Methods.Safe` name space for methods that return `null` on expected errors (exceptions).
- Renamed and moved `Methods.getSafeOneDeclaredInHierarchy` method to `Methods.Safe.getOneDeclaredInHierarchy`.
- Renamed and moved `Methods.getSafeGenericReturnType` method to `Methods.Safe.getGenericReturnType`.
- Added `Methods.Safe.getOneDeclared` methods to return a declared method from a class or an object.
- Added `Classes` class with reflection utility methods for classes.
- Removed `Reflection.getClass` in favor of `Classes.Safe.getOne` since it does the same thing.
- Added Java record support for `MethodType`.
- Added `BinaryOperators` utility class for common `BinaryOperator`s.
- Changed `ConversionStrategy.find` method to have the source field list parameter if the list is available for faster searches.
- Removed many stream operations from the converter for faster conversions. 

---

`1.0.9`

- Added `GenericType.isNotGenericClass` which returns true if the given class is not generic, false otherwise.
- Added `GenericType.of(Class, Type, Type)` which creates a generic type with only one generic argument.
- Added `GenericType.of(Class, Type)` which creates a generic type with only one generic argument with `null` as the owner type.
- Added `Comparables` class for utility methods for `Comparable` objects.
- Moved `JavaObjects.max` method to `Comparable` class.
- Moved `JavaObjects.min` method to `Comparable` class.
- Changed some methods to use the Java 21 switch pattern matching for improved readability.

---

`1.0.8`

- Added `Reflection.isClassPresent` to test if a class is present in the classpath.

---

`1.0.7`

- Renamed all `Fields` methods to follow the pattern `getAll*` for methods returning lists and `getOne*` for methods returning single fields.
- Renamed all `Methods` methods to follow the pattern `getAll*` for methods returning lists and `getOne*` for methods returning single methods.
- Renamed all `HandleMethods` methods to not contain the word "Method" anymore for brevity.

---

`1.0.6`

- Changed `Fields.IgnoreAccess.get` with field name as parameter to look for the field in the class hierarchy.
- Changed `Fields.IgnoreAccess.set` with field name as parameter to look for the field in the class hierarchy.
- Changed `Fields.IgnoreAccess.getStatic` with field name as parameter to look for the field in the class hierarchy because they are accessible through derived classes too.
- Changed `Fields.IgnoreAccess.setStatic` with field name as parameter to look for the field in the class hierarchy because they are accessible through derived classes too.
- Added `ThrowingBiFunction` to wrap a `BiFunction` that throws without the need for a `try`/`catch`.
- Added `MemberPredicates.isAbstract` to test if a member is abstract.
- Added `HandleMethods` utility class for faster method invoking using method handles.
- Added `Methods.getFunctionalInterfaceMethod` to find the functional interface method for a class/interface.
- Added `MethodSignature` record to hold a method signature for invocation caching.
- Changed all methods in `Methods` and `Fields` classes to use declared generic arguments instead of a wild card.
- Renamed `Fields.resetField` to `Fields.reset` and inverted parameters.
- Added support for setting private final fields.
- Renamed `Fields.setFieldValue` to `Fields.set`.
- Renamed `Fields.getFieldValue` to `Fields.get`.

---

`1.0.5`

- Upgraded parent to `3.5.3`.
- Moved `Methods.invokeMethodsWithAnnotation` to `Methods.IgnoreAccess.invokeWithAnnotation`.
- Moved `Methods.invokeWithOriginalException` to `Methods.IgnoreAccess.invokeWithOriginalException`.

---

`1.0.4`

- Updated dependencies to latest versions.
- Changed `GenericType.of` method to throw `ReflectionException` when the parameter is not of type `ParameterizedType`.
- Changed `GenericClass` to be mutable so that the generic argument type can be set dynamically.
- Upgraded parent to `3.5.0`.

---

`1.0.3`

- `Reflection.findSubclass` no longer throws `IllegalStateException` it throws `ReflectionException` instead.
- Added `Nullables.requireNull` for easier preconditions throwing an `IllegalArgumentException` if the parameter is not `null`.
- Added `JavaObjects.max` that returns the maximum of two `Comparable`s
- Added `JavaObjects.min` that returns the minimum of two `Comparable`s
- Updated parent to `3.4.5`
- Added `Methods.getCallerMethodName` with skipFrames parameter.
- Added `Consumers` class with utility methods for consumers.
- Added `Consumers.noBiConsumer` method that returns an empty `BiConsumer`.
- Added `Runnables` class with utility methods for runnables.
- Removed consumer and runnable methods from `Threads` class.

---

`1.0.2`

- First official release.

---

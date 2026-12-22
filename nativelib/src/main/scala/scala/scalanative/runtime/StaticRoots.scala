package scala.scalanative.runtime

import scala.scalanative.unsafe._

@extern
private[runtime] object StaticRoots {
  // Cache used by ArrayClassCache
  @name("scalanative_array_class_cache")
  var arrayClassCache: RawPtr = extern

  // A class, a string literal or a constant module: never collected
  @name("scalanative_is_static_object")
  def isStaticObject(obj: RawPtr): CBool = extern

  // Returns null when the pool is full
  @name("scalanative_alloc_runtime_class")
  def allocRuntimeClass(size: RawSize): RawPtr = extern

  @name("scalanative_runtime_class_pool_size")
  def runtimeClassPoolSize(): RawSize = extern

  @name("scalanative_runtime_class_pool")
  def runtimeClassPool(): RawPtr = extern

  @name("scalanative_runtime_class_pool_used")
  def runtimeClassPoolUsed(): RawSize = extern

  // Loaded images: the executable and the shared libraries of a granular
  // build, see staticSections.h
  @name("scalanative_images_count")
  def imagesCount(): RawSize = extern

  // SNImageSections of an image: {start, end} ranges, the fourth lists the RTTI
  // of its classes and traits, the fifth its string literals, only if
  // String.intern is reachable, the sixth {RTTI, RTTI size} of ObjectArray and
  // of its array classes. Null while the image is being registered.
  @name("scalanative_image_at")
  def imageAt(index: RawSize): RawPtr = extern
}

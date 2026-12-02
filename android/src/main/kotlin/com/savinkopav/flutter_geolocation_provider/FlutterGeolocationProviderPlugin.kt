package com.savinkopav.flutter_geolocation_provider

import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding

/** FlutterGeolocationProviderPlugin */
class FlutterGeolocationProviderPlugin: FlutterPlugin, ActivityAware {

  private var simpleGeolocationApi: SimpleGeolocationImpl? = null

  override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
    val api = SimpleGeolocationImpl(binding.applicationContext)
    simpleGeolocationApi = api
    SimpleGeolocationApi.setUp(binding.binaryMessenger, api)
  }

  override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
    val api = simpleGeolocationApi
    simpleGeolocationApi = null
    try {
      api?.onEngineDetach()
    } finally {
      SimpleGeolocationApi.setUp(binding.binaryMessenger, null)
    }
  }

  override fun onAttachedToActivity(binding: ActivityPluginBinding) {
    simpleGeolocationApi?.onActivityAttach(binding)
  }

  override fun onDetachedFromActivity() {
    simpleGeolocationApi?.onActivityDetach()
  }

  override fun onDetachedFromActivityForConfigChanges() {
    onDetachedFromActivity()
  }

  override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
    onAttachedToActivity(binding)
  }
}

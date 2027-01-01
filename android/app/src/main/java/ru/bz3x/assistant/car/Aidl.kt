package ru.bz3x.assistant.car

/* Файл собран скриптом android/tools/aidl_map.py из aidl_contracts.json. Руками не править. */

/** Один вызов Binder: дескриптор, код, признак oneway. */
class Rpc(val descriptor: String, val code: Int, val oneway: Boolean, val name: String)

object Aidl {
    object HardKey {
        const val DESCRIPTOR = "gxa.car.hardkey.IHardKeyPolicyManager"
        val addKeyEventCallBack = Rpc(DESCRIPTOR, 1, false, "addKeyEventCallBack")
        val removeKeyEventCallBack = Rpc(DESCRIPTOR, 2, false, "removeKeyEventCallBack")
        val addLongPressCallBack = Rpc(DESCRIPTOR, 4, false, "addLongPressCallBack")
        val removeLongPressCallBack = Rpc(DESCRIPTOR, 5, false, "removeLongPressCallBack")
        val isRegisteredScene = Rpc(DESCRIPTOR, 10, false, "isRegisteredScene")
    }

    object KeyCallback {
        const val DESCRIPTOR = "gxa.car.hardkey.IKeyEventCallback"
        val onKeyEvent = Rpc(DESCRIPTOR, 1, true, "onKeyEvent")
        val onKeyLongPress = Rpc(DESCRIPTOR, 2, true, "onKeyLongPress")
    }

    object Root {
        const val DESCRIPTOR = "com.gxa.lib.caradapter.ICarAdapterService"
        val getCarAdapterService = Rpc(DESCRIPTOR, 2, false, "getCarAdapterService")
    }

    object HvacAdapter {
        const val DESCRIPTOR = "com.syncore.space.caradapter.hvac.IHvacAdapterService"
        const val SUB = "hvac_adapter"
        val setVrHvacSwitch = Rpc(DESCRIPTOR, 81, false, "setVrHvacSwitch")
        val setVrHvacACSwitch = Rpc(DESCRIPTOR, 71, false, "setVrHvacACSwitch")
        val setVrHvacAutoSwitch = Rpc(DESCRIPTOR, 72, false, "setVrHvacAutoSwitch")
        val setVrHvacSyncSwitch = Rpc(DESCRIPTOR, 70, false, "setVrHvacSyncSwitch")
        val setVrHvacTemperature = Rpc(DESCRIPTOR, 79, false, "setVrHvacTemperature")
        val setVrHvacWindSpeed = Rpc(DESCRIPTOR, 97, false, "setVrHvacWindSpeed")
        val setVrHvacWindMode = Rpc(DESCRIPTOR, 75, false, "setVrHvacWindMode")
        val setVrDefrostSwitch = Rpc(DESCRIPTOR, 76, false, "setVrDefrostSwitch")
        val setVrHvacAirCirculationMode = Rpc(DESCRIPTOR, 74, false, "setVrHvacAirCirculationMode")
        val setVrHvacIonSwitch = Rpc(DESCRIPTOR, 73, false, "setVrHvacIonSwitch")
        val setPm25CleanReq = Rpc(DESCRIPTOR, 31, false, "setPm25CleanReq")
        val getHvacSwitchState = Rpc(DESCRIPTOR, 4, false, "getHvacSwitchState")
        val getHvacTemperature = Rpc(DESCRIPTOR, 7, false, "getHvacTemperature")
        val getHvacWindSpeed = Rpc(DESCRIPTOR, 13, false, "getHvacWindSpeed")
        val getHvacAcSt = Rpc(DESCRIPTOR, 9, false, "getHvacAcSt")
    }

    object Hvac {
        const val DESCRIPTOR = "com.gxa.lib.caradapter.hvac.IHvacAdapterService"
        const val SUB = "hvac"
        val setHvacSyncState = Rpc(DESCRIPTOR, 4, true, "setHvacSyncState")
        val getHvacSyncState = Rpc(DESCRIPTOR, 3, false, "getHvacSyncState")
    }

    object SeatAdapter {
        const val DESCRIPTOR = "com.syncore.space.caradapter.seatcontrol.ISeatControlAdapterService"
        const val SUB = "seat_control_adapter"
        val setHvacSeatHeatingLevel = Rpc(DESCRIPTOR, 26, false, "setHvacSeatHeatingLevel")
        val setHvacSeatVentilatingLevel = Rpc(DESCRIPTOR, 20, false, "setHvacSeatVentilatingLevel")
        val getHvacSeatHeatingLevel = Rpc(DESCRIPTOR, 29, false, "getHvacSeatHeatingLevel")
        val getHvacSeatVentilatingLevel = Rpc(DESCRIPTOR, 23, false, "getHvacSeatVentilatingLevel")
    }

    object BodyAdapter {
        const val DESCRIPTOR = "com.syncore.space.caradapter.bodyaccessories.IBodyAccessoriesAdapterService"
        const val SUB = "body_accessories_adapter"
        val setSteerHeatState = Rpc(DESCRIPTOR, 115, false, "setSteerHeatState")
        val getSteerHeatState = Rpc(DESCRIPTOR, 116, false, "getSteerHeatState")
        val setRearviewMirrorDeployment = Rpc(DESCRIPTOR, 61, false, "setRearviewMirrorDeployment")
        val setRearviewMirrorAntiGlare = Rpc(DESCRIPTOR, 12, false, "setRearviewMirrorAntiGlare")
        val setEnIALUserCfg = Rpc(DESCRIPTOR, 110, false, "setEnIALUserCfg")
        val getEnIALUserCfg = Rpc(DESCRIPTOR, 35, false, "getEnIALUserCfg")
        val setEnIALUserDefColor = Rpc(DESCRIPTOR, 36, false, "setEnIALUserDefColor")
        val setEnIALBrightnessLevel = Rpc(DESCRIPTOR, 31, false, "setEnIALBrightnessLevel")
        val setHeadLightMode = Rpc(DESCRIPTOR, 24, false, "setHeadLightMode")
        val setPhoneChargeOnAir = Rpc(DESCRIPTOR, 3, false, "setPhoneChargeOnAir")
    }

    object DoorAdapter {
        const val DESCRIPTOR = "com.syncore.space.caradapter.doorcontrol.IDoorControlAdapterService"
        const val SUB = "door_control_adapter"
        val setWindowPos = Rpc(DESCRIPTOR, 32, false, "setWindowPos")
        val getWindowPos = Rpc(DESCRIPTOR, 31, false, "getWindowPos")
        val setMultiDirectionalWindowPos = Rpc(DESCRIPTOR, 63, false, "setMultiDirectionalWindowPos")
        val setSunShadeOperation = Rpc(DESCRIPTOR, 55, false, "setSunShadeOperation")
        val getSunShadePosition = Rpc(DESCRIPTOR, 57, false, "getSunShadePosition")
        val setTailgateSwitchSt = Rpc(DESCRIPTOR, 44, false, "setTailgateSwitchSt")
        val setAllDoorLockState = Rpc(DESCRIPTOR, 20, false, "setAllDoorLockState")
        val getAllDoorLockState = Rpc(DESCRIPTOR, 21, false, "getAllDoorLockState")
    }

    object CarbinAdapter {
        const val DESCRIPTOR = "com.syncore.space.caradapter.carbin.ICarbinAdapterService"
        const val SUB = "carbin_adapter"
        val unLockPowerFillerCap = Rpc(DESCRIPTOR, 22, false, "unLockPowerFillerCap")
        val getPowerFillerCapSt = Rpc(DESCRIPTOR, 21, false, "getPowerFillerCapSt")
        val getTailgateOpenStatus = Rpc(DESCRIPTOR, 56, false, "getTailgateOpenStatus")
    }

    object IntelligentAdapter {
        const val DESCRIPTOR = "com.syncore.space.caradapter.intelligentsetting.IIntelligentSettingAdapterService"
        const val SUB = "intelligent_setting_adapter"
        val recallFLSeatMemory = Rpc(DESCRIPTOR, 148, false, "recallFLSeatMemory")
    }

    object Cabin {
        const val DESCRIPTOR = "com.gxa.lib.caradapter.cabin.ICabinService"
        const val SUB = "cabin"
        val setVrRoomLampReq = Rpc(DESCRIPTOR, 188, true, "setVrRoomLampReq")
    }

    object Avm {
        const val DESCRIPTOR = "com.gxa.lib.caradapter.avm.ICarAvmService"
        const val SUB = "avm"
        val setAvmVRSvmSwitch = Rpc(DESCRIPTOR, 7, true, "setAvmVRSvmSwitch")
        val getAvmDisplaySt = Rpc(DESCRIPTOR, 3, false, "getAvmDisplaySt")
    }

    object ChassisAdapter {
        const val DESCRIPTOR = "com.syncore.space.caradapter.chassiscontrol.IChassisControlAdapterService"
        const val SUB = "chassis_control_adapter"
        val getInstrumentCarSpeed = Rpc(DESCRIPTOR, 215, false, "getInstrumentCarSpeed")
        val getCarSpeedVd = Rpc(DESCRIPTOR, 146, false, "getCarSpeedVd")
        val getCarGearMode = Rpc(DESCRIPTOR, 36, false, "getCarGearMode")
        val getTirePressure = Rpc(DESCRIPTOR, 90, false, "getTirePressure")
        val setDriveModeCurrent = Rpc(DESCRIPTOR, 17, false, "setDriveModeCurrent")
        val getDriveModeCurrent = Rpc(DESCRIPTOR, 18, false, "getDriveModeCurrent")
        val setEnergyRecoverLevel = Rpc(DESCRIPTOR, 138, true, "setEnergyRecoverLevel")
        val getEnergyRecoverLevel = Rpc(DESCRIPTOR, 137, false, "getEnergyRecoverLevel")
        val setAvhSoftSwitch = Rpc(DESCRIPTOR, 3, false, "setAvhSoftSwitch")
        val getAvhSoftSwitch = Rpc(DESCRIPTOR, 4, false, "getAvhSoftSwitch")
    }

    object General {
        const val DESCRIPTOR = "com.gxa.lib.caradapter.general.ICarGeneralService"
        const val SUB = "general"
        val getClusterVehicleRangeMileage = Rpc(DESCRIPTOR, 297, false, "getClusterVehicleRangeMileage")
    }

    object DriveModeAdapter {
        const val DESCRIPTOR = "com.syncore.space.caradapter.drivemode.IDriveModeAdapterService"
        const val SUB = "drive_mode_adapter"
        val getDriveModeBattDisp = Rpc(DESCRIPTOR, 4, false, "getDriveModeBattDisp")
    }

    object ClusterAdapter {
        const val DESCRIPTOR = "com.syncore.space.caradapter.cluster.IClusterAdapterService"
        const val SUB = "cluster_adapter"
        val getTotalMileage = Rpc(DESCRIPTOR, 7, false, "getTotalMileage")
    }

    object Power {
        const val DESCRIPTOR = "gxa.car.power.ICarPowerBinder"
        val getBrightness = Rpc(DESCRIPTOR, 5, false, "getBrightness")
        val setBrightness = Rpc(DESCRIPTOR, 6, false, "setBrightness")
        val setScreenOn = Rpc(DESCRIPTOR, 21, false, "setScreenOn")
        val setCarPowerModeWithDisplayID = Rpc(DESCRIPTOR, 22, false, "setCarPowerModeWithDisplayID")
    }

    object BinderPool {
        const val DESCRIPTOR = "com.iflytek.autofly.mediarpc.v2.IBinderPool"
        val queryBinder = Rpc(DESCRIPTOR, 1, false, "queryBinder")
    }

    object MediaPlayer {
        const val DESCRIPTOR = "com.iflytek.autofly.mediarpc.v2.IMediaPlayer"
        val playPrev = Rpc(DESCRIPTOR, 1, false, "playPrev")
        val playNext = Rpc(DESCRIPTOR, 2, false, "playNext")
        val play = Rpc(DESCRIPTOR, 3, false, "play")
        val pause = Rpc(DESCRIPTOR, 4, false, "pause")
    }

    object MediaCommon {
        const val DESCRIPTOR = "com.iflytek.autofly.mediarpc.v2.IMediaCommon"
        val getPlayState = Rpc(DESCRIPTOR, 6, false, "getPlayState")
        val getCurrentAudio = Rpc(DESCRIPTOR, 7, false, "getCurrentAudio")
    }

    /** com.syncore.space.caradapter.constant.common.AreaID, по номеру */
    object Area {
        const val FRONT = 0
        const val REAR = 1
        const val FRONT_LEFT = 2
        const val FRONT_RIGHT = 3
        const val REAR_LEFT = 4
        const val REAR_RIGHT = 5
        const val GLOBAL = 24
    }

    /** com.syncore.space.caradapter.constant.common.CommonState, по номеру */
    object Common {
        const val COMMON_STATE_OFF = 1
        const val COMMON_STATE_ON = 2
        const val COMMON_SUCCEED = 3
        const val COMMON_FAIL = 4
        const val NOT_ACTIVE = 18
        const val ACTIVE = 19
    }

    /** com.syncore.space.caradapter.constant.common.Level, по номеру */
    object Level {
        const val LEVEL_OFF = 0
        const val LEVEL_1 = 1
        const val LEVEL_2 = 2
        const val LEVEL_3 = 3
        const val LEVEL_4 = 4
        const val LEVEL_5 = 5
        const val LEVEL_6 = 6
        const val LEVEL_7 = 7
        const val LEVEL_8 = 8
    }

    /** com.syncore.space.caradapter.constant.hvac.HvacWindMode, по номеру */
    object WindMode {
        const val HVAC_FACE_MODE = 0
        const val HVAC_FACE_FOOT_MODE = 1
        const val HVAC_FOOT_MODE = 2
        const val HVAC_FOOT_DEFROST_MODE = 3
        const val HVAC_DEFROST_MODE = 4
    }

    /** com.syncore.space.caradapter.constant.hvac.HvacAirCirculation, по номеру */
    object Circulation {
        const val HVAC_AIR_INNER_CIRCULATION = 1
        const val HVAC_AIR_OUTSIDE_CIRCULATION = 2
        const val HVAC_AIR_AUTO_INNER_OUTSIDE_CIRCULATION = 4
    }

    /** com.syncore.space.caradapter.constant.hvac.HvacIonPopupReq, по номеру */
    object IonPopup {
        const val HVAC_ION_POPUP_REQ = 0
        const val HVAC_ION_POPUP_NO_REQ = 1
    }

    /** com.syncore.space.caradapter.constant.RearViewMirrorActionMode, по номеру */
    object Mirror {
        const val FOLD = 1
        const val UNFOLD = 2
    }

    /** com.syncore.space.caradapter.constant.HeadLightMode, по номеру */
    object HeadLight {
        const val NOT_ACTIVE = 0
        const val POSITION_LIGHT = 1
        const val LOW_BEAM = 2
        const val AUTO_LIGHT = 3
    }

    /** com.syncore.space.caradapter.constant.SunRoofShadeAction, по номеру */
    object SunShade {
        const val STOP = 0
        const val FULLY_CLOSE = 1
        const val FULLY_OPEN = 4
    }

    /** com.syncore.space.caradapter.constant.TailgateSwitchSt, по номеру */
    object Tailgate {
        const val PLG_STOP = 0
        const val PLG_OPEN = 1
        const val PLG_CLOSE = 2
    }

    /** com.syncore.space.caradapter.constant.DoorLockState, по номеру */
    object DoorLock {
        const val LOCK_DOOR = 0
        const val UN_LOCK_DOOR = 1
    }

    /** com.syncore.space.caradapter.constant.DriveModeState, по номеру */
    object DriveMode {
        const val SPORT_MODE = 2
        const val NORMAL_MODE = 4
        const val ECO_MODE = 5
    }

    /** com.syncore.space.caradapter.constant.AutoHoldState, по номеру */
    object AutoHold {
        const val OFF = 0
        const val ON = 1
        const val STANDBY = 2
        const val FAILURE = 3
    }

    /** com.syncore.space.caradapter.constant.GearMode, по номеру */
    object Gear {
        const val OFF = 0
        const val D = 1
        const val P = 2
        const val R = 3
        const val N = 4
    }

    /** com.syncore.space.caradapter.constant.ValidStatus, по номеру */
    object SpeedValid {
        const val NOT_VALID = 0
        const val VALID = 1
    }

    /** com.syncore.space.caradapter.constant.common.ButtonState, по номеру */
    object Button {
        const val RELEASE = 0
        const val PRESS = 1
    }

    /** Цвета фоновой подсветки: номера COLOR_n штатного голоса */
    val COLORS = mapOf(
        "желтый" to 9,
        "голубой" to 26,
        "синий" to 22,
        "зеленый" to 31,
        "красный" to 15,
        "фиолетовый" to 19,
        "розовый" to 3,
        "белый" to 1,
        "оранжевый" to 12,
    )
}

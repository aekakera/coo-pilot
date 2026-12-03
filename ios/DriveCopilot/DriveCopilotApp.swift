import AVFoundation
import MapKit
import SwiftUI

@main
@MainActor
struct DriveCopilotApp: App {
    var body: some Scene {
        WindowGroup {
            DriverHome()
        }
    }
}

private enum DriverTab: Hashable { case orders, voice, history, settings }

@MainActor
struct DriverHome: View {
    @StateObject private var model = DriverModel()
    @Environment(\.scenePhase) private var phase
    @Environment(\.colorScheme) private var scheme
    @State private var tab: DriverTab = .orders
    @State private var selected: DriverOrder?
    @State private var showNotices = false
    @State private var showDemand = false
    @State private var showSakhaLetters = false
    @State private var message = ""
    @AppStorage("driver_appearance") private var appearance = "system"

    private var palette: Palette {
        Palette(dark: appearance == "dark" || appearance == "night" || (appearance == "system" && scheme == .dark),
                night: appearance == "night")
    }

    private func t(_ text: String) -> String { localized(text, model.language) }

    var body: some View {
        TabView(selection: $tab) {
            NavigationStack {
                screen {
                    if let state = model.state {
                        summary(state)
                        if !state.demand.isEmpty {
                            Button { showDemand = true } label: {
                                Label(t("Спрос по зонам"), systemImage: "map")
                                    .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                            }
                            .buttonStyle(.bordered)
                        }
                        if state.orders.isEmpty {
                            Text(t("Заказов пока нет")).foregroundStyle(.secondary)
                        }
                        ForEach(state.orders) { order in
                            orderCard(order, recommended: order.id == state.recommendation?.id)
                        }
                    }
                }
                .navigationTitle(t("Заказы"))
                .toolbar {
                    Button { showNotices = true } label: {
                        Image(systemName: "bell")
                    }
                    .accessibilityLabel(Text(t("Уведомления")))
                }
            }
            .tabItem { Label(t("Заказы"), systemImage: "list.bullet") }
            .tag(DriverTab.orders)

            NavigationStack {
                screen { assistant }
                    .navigationTitle(t("Копилот"))
            }
            .tabItem { Label(t("Копилот"), systemImage: "waveform") }
            .tag(DriverTab.voice)

            NavigationStack {
                screen {
                    if let state = model.state {
                        summary(state)
                        ForEach(Array(state.history.reversed().enumerated()), id: \.offset) { item in
                            VStack(alignment: .leading, spacing: 4) {
                                Text(t(item.element.speaker == "driver" ? "Вы" : "Помощник"))
                                    .font(.caption).foregroundStyle(.secondary)
                                Text(item.element.text)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(14)
                            .background(palette.panel, in: RoundedRectangle(cornerRadius: 16))
                        }
                        if let file = model.logFile {
                            ShareLink(item: file) { Label(t("Поделиться log.csv"), systemImage: "square.and.arrow.up") }
                        } else {
                            Button { Task { await model.exportLog() } } label: {
                                Label(t("Скачать log.csv"), systemImage: "arrow.down.doc")
                            }
                        }
                    }
                }
                .navigationTitle(t("История смены"))
            }
            .tabItem { Label(t("История"), systemImage: "clock") }
            .tag(DriverTab.history)

            NavigationStack {
                DriverSettings(model: model, appearance: $appearance)
                    .navigationTitle(t("Настройки"))
            }
            .tabItem { Label(t("Ещё"), systemImage: "slider.horizontal.3") }
            .tag(DriverTab.settings)
        }
        .environment(\.locale, Locale(identifier: model.language == .sakha ? "sah-RU" : "ru-RU"))
        .preferredColorScheme(appearance == "system" ? nil : palette.dark ? .dark : .light)
        .tint(palette.accent)
        .task { await model.poll() }
        .onChange(of: phase) { state in
            if state == .active { model.sceneIsActive(true) }
            if state == .background { model.sceneIsActive(false) }
        }
        .onChange(of: tab) { if $0 != .voice { model.cancelInput() } }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification)) { notification in
            let code = (notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? NSNumber)?.uintValue
            if code == AVAudioSession.InterruptionType.began.rawValue { model.cancelInput() }
        }
        .sheet(item: $selected) { order in
            OrderDetails(order: order, palette: palette, language: model.language) { text in
                if await model.submit(text, orderId: order.id) { return nil }
                return model.banner.isEmpty ? "Не удалось отправить команду." : model.banner
            }
            .presentationDetents([.fraction(0.35), .medium, .large])
            .presentationDragIndicator(.visible)
        }
        .sheet(isPresented: $showNotices) {
            NavigationStack {
                screen {
                    if let notices = model.state?.notifications, !notices.isEmpty {
                        ForEach(notices) { order in orderCard(order, recommended: true) }
                    } else {
                        Text(t("Уведомлений пока нет")).foregroundStyle(.secondary)
                    }
                }
                .navigationTitle(t("Уведомления"))
                .toolbar { Button(t("Готово")) { showNotices = false } }
            }
        }
        .sheet(isPresented: $showDemand) {
            NavigationStack {
                List(model.state?.demand ?? []) { zone in
                    LabeledContent(zoneName(zone.zone, model.language), value: zone.orders.map { String($0) } ?? "—")
                }
                .navigationTitle(t("Спрос по зонам"))
                .toolbar { Button(t("Готово")) { showDemand = false } }
            }
        }
    }

    private func screen<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 12) {
                if !model.banner.isEmpty {
                    Text(t(model.banner))
                        .foregroundStyle(.red)
                        .accessibilityIdentifier("server.notice")
                }
                if model.state == nil {
                    if model.banner.isEmpty {
                        VStack(alignment: .leading, spacing: 12) {
                            ProgressView(t("Открываем смену…"))
                            RoundedRectangle(cornerRadius: 12).fill(palette.panel).frame(height: 76)
                                .accessibilityHidden(true)
                        }
                    } else {
                        Button(t("Повторить")) { Task { await model.refresh() } }
                    }
                }
                content()
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
        }
        .background(palette.background)
        .scrollDismissesKeyboard(.interactively)
        .refreshable { await model.refresh() }
    }

    private func summary(_ state: DriverState) -> some View {
        HStack(alignment: .center) {
            VStack(alignment: .leading, spacing: 3) {
                Text(state.stats.earnings.map(rubles) ?? "—").font(.system(.title2, design: .default, weight: .bold))
                Text("\(t("За смену")) · \(t("Поездок")) \(state.stats.completed)").font(.caption).foregroundStyle(.secondary)
            }
            Spacer()
            Button {
                Task { await model.playback(state.playing ? "pause" : "play") }
            } label: {
                Label(t(state.playing ? "На линии" : "Запустить"), systemImage: state.playing ? "pause.fill" : "play.fill")
                    .font(.subheadline.weight(.semibold))
                    .frame(minHeight: 44)
            }
            .accessibilityHint(state.playing ? "Поставить смену на паузу" : "Начать воспроизведение смены")
            .disabled(model.busy || state.progress >= 1)
            .padding(.horizontal, 10)
            .background(palette.soft, in: RoundedRectangle(cornerRadius: 10))
        }
        .padding(14)
        .background(palette.panel, in: RoundedRectangle(cornerRadius: 16))
    }

    private func orderCard(_ order: DriverOrder, recommended: Bool) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(rubles(order.price))
                    .font(.system(.largeTitle, design: .default, weight: .bold))
                    .monospacedDigit()
                Spacer()
                if recommended {
                    Text(t("Совет помощника")).font(.caption.weight(.semibold))
                        .padding(.horizontal, 10).padding(.vertical, 6)
                        .foregroundStyle(palette.accent)
                        .background(palette.soft, in: Capsule())
                }
            }
            RouteText(order: order, language: model.language)
            HStack {
                Button(t(order.decision == nil ? "Принять" : "Решение записано")) {
                    Task { await model.submit("Бери", orderId: order.id) }
                }
                .buttonStyle(DriverActionStyle(palette: palette))
                .disabled(model.busy || order.decision != nil)
                Button {
                    if showNotices {
                        showNotices = false
                        Task { @MainActor in
                            try? await Task.sleep(nanoseconds: 350_000_000)
                            selected = order
                        }
                    } else { selected = order }
                } label: {
                    Image(systemName: "chevron.right")
                        .frame(width: 48, height: 48)
                        .background(palette.background, in: RoundedRectangle(cornerRadius: 12))
                }
                .accessibilityLabel(Text(t("Детали заказа")))
            }
        }
        .padding(14)
        .background(palette.panel, in: RoundedRectangle(cornerRadius: 16))
    }

    private var assistant: some View {
        VStack(alignment: .leading, spacing: 14) {
            if !model.reply.isEmpty {
                Text(model.reply).font(.headline)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(14)
                    .background(palette.soft, in: RoundedRectangle(cornerRadius: 16))
            } else {
                Text(t("Чем помочь?")).font(.headline)
            }
            if !model.caption.isEmpty || !model.transcript.isEmpty {
                VStack(alignment: .leading, spacing: 4) {
                    Text(model.caption).font(.caption.weight(.semibold)).foregroundStyle(.secondary)
                    if !model.transcript.isEmpty {
                        Text(model.transcript)
                            .font(.title3.weight(.medium))
                            .accessibilityIdentifier("voice.transcript")
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(14)
                .background(palette.panel, in: RoundedRectangle(cornerRadius: 14))
            }
            if model.language == .russian {
              VStack(spacing: 10) {
                Button { model.toggleRecording() } label: {
                    Image(systemName: model.voiceState == .recording ? "stop.fill" : "mic.fill")
                        .font(.system(size: 27, weight: .semibold))
                        .frame(width: 76, height: 76)
                        .foregroundStyle(palette.onAccent)
                        .background(palette.accent, in: Circle())
                }
                .accessibilityLabel(model.voiceState == .recording ? "Остановить запись" : "Микрофон")
                .accessibilityIdentifier("voice.microphone")
                Text(model.voiceState == .reply ? "Помощник отвечает" : "Нажмите, чтобы говорить")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
              }
              .frame(maxWidth: .infinity)
              .padding(.vertical, 24)
            } else {
                Text(t("Якутский доступен в чате."))
                    .font(.footnote).foregroundStyle(.secondary)
            }
            TextField(t("Сообщение"), text: $message, axis: .vertical)
                .textFieldStyle(.roundedBorder)
                .lineLimit(1...4)
                .autocorrectionDisabled(model.language == .sakha)
            if model.language == .sakha {
                DisclosureGroup(t("Буквы саха тыла"), isExpanded: $showSakhaLetters) {
                    LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 5), count: 5), spacing: 5) {
                        ForEach(Array("ҔҤӨҺҮҕҥөһү"), id: \.self) { letter in
                            Button(String(letter)) {
                                if message.count < 240 { message.append(letter) }
                            }
                            .buttonStyle(.bordered)
                            .frame(minHeight: 44)
                        }
                    }
                    .padding(.top, 8)
                }
            }
            Button(t("Отправить")) {
                Task {
                    let sent = message
                    if await model.ask(sent), message == sent { message = "" }
                }
            }
            .buttonStyle(DriverActionStyle(palette: palette))
            .disabled(model.busy || message.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        }
        .disabled(model.state == nil)
    }
}

private struct OrderDetails: View {
    let order: DriverOrder
    let palette: Palette
    let language: DriverLanguage
    let submit: (String) async -> String?
    @Environment(\.dismiss) private var dismiss
    @State private var bid = ""
    @State private var editingBid = false
    @State private var sending = false
    @State private var problem = ""
    private func t(_ text: String) -> String { localized(text, language) }

    private var validAmount: Int? {
        guard let value = Int(bid), (1...100_000).contains(value) else { return nil }
        return value
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    Text(rubles(order.price)).font(.system(.largeTitle, design: .default, weight: .bold))
                    RouteText(order: order, language: language)
                    if !problem.isEmpty { Text(problem).foregroundStyle(.red) }
                    if !order.reasons.isEmpty {
                        Text(order.reasons.joined(separator: " · ")).foregroundStyle(.secondary)
                    }
                    if let map = OrderMap(order) { map.frame(height: 190).clipShape(RoundedRectangle(cornerRadius: 14)) }
                    if let proposed = order.bid {
                        LabeledContent(t("Рекомендация"), value: rubles(proposed))
                            .padding(14).background(palette.soft, in: RoundedRectangle(cornerRadius: 12))
                    }
                    if editingBid {
                        TextField(t("Сумма ставки"), text: $bid).keyboardType(.numberPad)
                            .font(.title2.weight(.bold))
                            .padding(12).background(palette.panel, in: RoundedRectangle(cornerRadius: 12))
                        Button(t("Записать ставку")) {
                            guard let amount = validAmount else { return }
                            send("Ставь \(amount)")
                        }
                        .buttonStyle(DriverActionStyle(palette: palette))
                        .disabled(validAmount == nil || sending)
                    } else if order.decision == nil {
                        Button(t("Принять за") + " " + rubles(order.price)) { send("Бери") }
                            .buttonStyle(DriverActionStyle(palette: palette))
                            .disabled(sending)
                        Button(t("Своя ставка")) {
                            bid = String(order.bid ?? order.price)
                            editingBid = true
                        }
                        .buttonStyle(.bordered)
                        .frame(maxWidth: .infinity)
                    }
                }
                .padding(18)
            }
            .background(palette.background)
            .navigationTitle(t(editingBid ? "Ставка" : "Детали заказа"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button(t("Закрыть")) { dismiss() } }
        }
    }

    private func send(_ text: String) {
        sending = true
        Task {
            problem = await submit(text) ?? ""
            sending = false
            if problem.isEmpty { dismiss() }
        }
    }
}

private struct RouteText: View {
    let order: DriverOrder
    let language: DriverLanguage
    var body: some View {
        VStack(alignment: .leading, spacing: 5) {
            Label(zoneName(order.fromZone, language), systemImage: "circle.fill")
            Label(zoneName(order.toZone, language), systemImage: "mappin")
            if let meters = order.pickupM {
                Text("\((Double(meters) / 1000).formatted(.number.precision(.fractionLength(0...1)).locale(russian))) км · \(localized("До подачи", language))")
                    .font(.footnote).foregroundStyle(.secondary)
            }
        }
    }
}

private struct OrderMap: View {
    struct Stop: Identifiable {
        let id: String
        let point: CLLocationCoordinate2D
    }
    private let stops: [Stop]
    @State private var region: MKCoordinateRegion

    init?(_ order: DriverOrder) {
        func stop(_ title: String, _ lat: Double?, _ lon: Double?) -> Stop? {
            guard let lat, let lon else { return nil }
            let point = CLLocationCoordinate2D(latitude: lat, longitude: lon)
            return CLLocationCoordinate2DIsValid(point) ? Stop(id: title, point: point) : nil
        }
        let points = [
            stop("Подача", order.pickupLat, order.pickupLon),
            stop("Назначение", order.destinationLat, order.destinationLon)
        ].compactMap { $0 }
        guard let first = points.first?.point, let last = points.last?.point else { return nil }
        stops = points
        let center = CLLocationCoordinate2D(latitude: (first.latitude + last.latitude) / 2, longitude: (first.longitude + last.longitude) / 2)
        let span = MKCoordinateSpan(latitudeDelta: max(0.012, abs(last.latitude - first.latitude) * 1.5),
                                    longitudeDelta: max(0.016, abs(last.longitude - first.longitude) * 1.5))
        _region = State(initialValue: MKCoordinateRegion(center: center, span: span))
    }

    var body: some View {
        Map(coordinateRegion: $region, annotationItems: stops) { stop in
            MapMarker(coordinate: stop.point, tint: .green)
        }
        .accessibilityLabel("Точки заказа на карте")
    }
}

@MainActor
private struct DriverSettings: View {
    @ObservedObject var model: DriverModel
    @Binding var appearance: String
    @State private var fare = ""
    @State private var pickup = ""
    private func t(_ text: String) -> String { localized(text, model.language) }

    var body: some View {
        Form {
            if !model.banner.isEmpty { Text(model.banner).foregroundStyle(.red) }
            Section(t("Приложение")) {
                Picker(t("Язык"), selection: $model.language) {
                    Text("Русский").tag(DriverLanguage.russian)
                    Text("Саха тыла").tag(DriverLanguage.sakha)
                }
                Picker(t("Оформление"), selection: $appearance) {
                    Text(t("Как в системе")).tag("system")
                    Text(t("Светлое")).tag("light")
                    Text(t("Тёмное")).tag("dark")
                    Text(t("Ночное")).tag("night")
                }
            }
            Section(t("Помощник")) {
                if model.language == .russian { Toggle(t("Озвучивать ответы"), isOn: $model.sound) }
                else { Text(t("Голос на саха тыла недоступен. Используйте чат.")).foregroundStyle(.secondary) }
                if let connection = model.connection {
                    LabeledContent("GigaChat", value: connection.status == "ready" ? connection.model ?? t("Подключён")
                                   : t(connection.status == "offline" ? "Вне сети" : "Не настроен"))
                }
                Button(t("Проверить связь")) { Task { await model.checkCopilot() } }
            }
            if model.state != nil {
                Section(t("Заказы")) {
                    TextField(t("Минимальная цена, ₽"), text: $fare).keyboardType(.numberPad)
                    TextField(t("До подачи, км"), text: $pickup).keyboardType(.decimalPad)
                    Button(t("Сохранить фильтры")) {
                        Task {
                            let distance = Double(pickup.replacingOccurrences(of: ",", with: "."))
                            await model.saveProfile(Int(fare) ?? 0, distance)
                        }
                    }
                    .disabled(model.busy || (!fare.isEmpty && Int(fare) == nil)
                              || (!pickup.isEmpty && Double(pickup.replacingOccurrences(of: ",", with: ".")) == nil))
                }
                Section(t("Смена")) {
                    Button(t("Начать заново")) { Task { await model.playback("restart") } }
                }
            }
        }
        .onAppear {
            fare = model.state?.profile.minFare.map { String($0) } ?? ""
            pickup = model.state?.profile.maxPickupKm.map { $0.formatted(.number.locale(russian)) } ?? ""
        }
        .task { await model.checkCopilot() }
    }
}

private struct Palette {
    let dark: Bool
    let night: Bool
    var accent: Color { dark ? Color(red: 0.588, green: 0.918, blue: 0.157) : Color(red: 0.078, green: 0.392, blue: 0.078) }
    var onAccent: Color { dark ? Color(white: 0.118) : .white }
    var soft: Color { dark ? Color(red: 0.235, green: 0.286, blue: 0.208) : Color(red: 0.91, green: 0.96, blue: 0.84) }
    var panel: Color { dark ? Color(red: 0.184, green: 0.204, blue: 0.239) : .white }
    var background: Color {
        if night { return Color(red: 0.118, green: 0.141, blue: 0.149) }
        return dark ? Color(red: 0.216, green: 0.235, blue: 0.275) : Color(red: 0.957, green: 0.961, blue: 0.969)
    }
}

private struct DriverActionStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    let palette: Palette
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.body.weight(.semibold))
            .frame(maxWidth: .infinity, minHeight: 48)
            .foregroundStyle(palette.onAccent)
            .background(palette.accent.opacity(enabled ? (configuration.isPressed ? 0.8 : 1) : 0.45),
                        in: RoundedRectangle(cornerRadius: 12))
    }
}

private let russian = Locale(identifier: "ru_RU")
private func rubles(_ value: Int) -> String { value.formatted(.number.locale(russian)) + " ₽" }
private func zoneName(_ value: String?, _ language: DriverLanguage) -> String {
    value.map { localized("Зона", language) + " " + $0 } ?? localized("Зона не указана", language)
}

private let sakhaLabels: [String: String] = [
    "Язык": "Тыл", "Настройки": "Туруоруулар", "Оформление": "Тас көстүү", "Приложение": "Бырагыраамма",
    "Светлое": "Сырдык", "Тёмное": "Хараҥа", "Ночное": "Түүнҥү", "Как в системе": "Тэрил туруоруутунан",
    "Заказы": "Сакаастар", "Заказов пока нет": "Сакаас суох", "Детали заказа": "Сакаас туһунан",
    "Уведомления": "Биллэриилэр", "Уведомлений пока нет": "Биллэрии суох", "Помощник": "Көмөлөһөөччү",
    "Копилот": "Копилот", "Чем помочь?": "Туохха көмөлөһүйүм?", "Буквы саха тыла": "Саха буукубалара",
    "История": "История", "История смены": "Үлэ кэмэ историята", "Ещё": "Эбии",
    "Смена": "Үлэ кэмэ", "За смену": "Үлэ кэмигэр", "Поездок": "Айаннар", "На линии": "Линияҕа",
    "Готово": "Бүттэ", "Запустить": "Саҕалаа", "Начать заново": "Саҥаттан саҕалаа",
    "Совет помощника": "Көмөлөһөөччү сүбэтэ", "Вы": "Эн", "Принять": "Ыл", "Принять за": "Ыл",
    "Своя ставка": "Бэйэҥ сыанаҥ", "Записать ставку": "Сыананы суруй", "Сумма ставки": "Сыана",
    "Ставка": "Сыана", "Закрыть": "Сап", "Повторить": "Хатылаа", "Сообщение": "Сурук", "Отправить": "Ыыт",
    "Подключён": "Холбоммут", "Вне сети": "Ситим суох", "Не настроен": "Холбоно илик",
    "Проверить связь": "Ситими бэрэбиэркэлээ", "Зона": "Сириилэ", "Зона не указана": "Сир бэлиэтэммэтэх",
    "Минимальная цена, ₽": "Аҕыйах сыана, ₽", "Сохранить фильтры": "Талыыны бигэргэт",
    "Рекомендация": "Сүбэ", "Решение записано": "Бэлиэтэннэ", "До подачи": "Кэлэр сиргэ диэри",
    "До подачи, км": "Кэлэр сиргэ диэри, км", "Открываем смену…": "Үлэ кэмин аһабыт…",
    "Спрос по зонам": "Сириилэринэн сакаастар", "Скачать log.csv": "log.csv хачайдаа",
    "Якутский доступен в чате.": "Сахалыы суруйуҥ.",
]

private func localized(_ text: String, _ language: DriverLanguage) -> String {
    language == .sakha ? sakhaLabels[text] ?? text : text
}
